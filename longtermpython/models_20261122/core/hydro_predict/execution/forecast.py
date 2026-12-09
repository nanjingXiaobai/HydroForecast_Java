from pathlib import Path
import numpy as np
import pandas as pd
import torch
from ..output.report import write_forecast_outputs, write_ranked_analog_outputs
from ..kernel.model import build_model_for_feature_count
from ..kernel.analog import (analog_forecast_for_start, apply_seasonal_floor, blend_forecasts,
    build_seasonal_floor_matrix, build_similar_process_detail_tables,candidate_start_indices)
from ..kernel.bundle import scaler_from_metadata,write_json


def _resolve(root, value):
    path = Path(value)
    return str(path if path.is_absolute() else root / path)

def _single_forecast(root: Path, station: dict, runtime: dict, forecast_start: str) -> None:
    if station['model_type']=='simple_seasonal':
        from .simple_forecast import single_simple_forecast
        single_simple_forecast(station,forecast_start)
        return
    random_seed = int(runtime.get("random_seed", 42))
    np.random.seed(random_seed)
    torch.manual_seed(random_seed)
    if torch.cuda.is_available():
        torch.cuda.manual_seed_all(random_seed)
    model_path = _resolve(root, station["model_weights"])
    output_dir = Path(_resolve(root, station["output_dir"]))
    output_dir.mkdir(parents=True, exist_ok=True)
    data_path = _resolve(root, station["data_path"])
    requested_device=station.get('_execution',{}).get('device','cpu')
    device = torch.device(('cuda' if torch.cuda.is_available() else 'cpu') if requested_device=='auto' else requested_device)
    checkpoint = torch.load(model_path, map_location=device, weights_only=False)
    if checkpoint.get('feature_cols') != station['_metadata']['feature_cols'] or checkpoint.get('train_end_date') != station['_metadata']['train_end_date']:
        raise ValueError('模型权重与模型说明不匹配')
    trained_features = checkpoint.get("feature_cols")
    features = list(trained_features or station["feature_cols"])
    seq_len = int(runtime.get("history_window_months", 24))
    label_len = int(runtime.get("label_window_months", 12))
    pred_len = int(runtime.get("forecast_horizon_months", 12))
    requested_start = pd.Timestamp(forecast_start)
    start = requested_start
    if start != start.to_period('M').to_timestamp():
        raise ValueError('起报日期必须为月初')

    raw = pd.read_csv(data_path)
    raw["time"] = pd.to_datetime(raw["time"])
    raw = raw.sort_values("time").reset_index(drop=True)
    if any(column not in raw.columns for column in features):
        missing = [column for column in features if column not in raw.columns]
        raise ValueError(f"stations {station['station_id']} 输入数据缺少列: {missing}")
    original = raw.copy()
    times = pd.DatetimeIndex(raw["time"])
    insertion = int(times.searchsorted(start))
    if insertion < seq_len:
        raise ValueError(f"stations {station['station_id']} 在 {start:%Y-%m} 前不足 {seq_len} 个月历史数据")
    if start not in times:
        placeholder = {column: np.nan for column in raw.columns}
        placeholder["time"] = start
        raw = pd.concat([raw.iloc[:insertion], pd.DataFrame([placeholder]), raw.iloc[insertion:]], ignore_index=True)
        times = pd.DatetimeIndex(raw["time"])
        insertion = int(np.flatnonzero(times == start)[0])

    scaler = scaler_from_metadata(station["_metadata"])
    if scaler is None:
        raise RuntimeError("训练集标准化器未生成")
    values = raw[features].to_numpy(dtype=float)
    scaled = scaler.transform(values).astype(np.float32)
    if not np.isfinite(scaled[insertion - seq_len:insertion]).all():
        raise ValueError(f"stations {station['station_id']} 起报窗口存在缺失值")

    x = torch.from_numpy(scaled[insertion - seq_len:insertion][None, ...])
    decoder_history = torch.from_numpy(scaled[insertion - label_len:insertion][None, ...])
    decoder_future = torch.zeros((1, pred_len, len(features)), dtype=torch.float32)
    target_idx = features.index("inflow")
    dec_inp = torch.cat([decoder_history, decoder_future], dim=1)
    month_mark = ((times.month.to_numpy(dtype=np.float32) - 1.0) / 11.0).reshape(-1, 1)
    x_mark = torch.from_numpy(month_mark[insertion - seq_len:insertion][None, ...])
    future_times = pd.date_range(start, periods=pred_len, freq="MS")
    future_mark = ((future_times.month.to_numpy(dtype=np.float32) - 1.0) / 11.0).reshape(-1, 1)
    y_mark = torch.from_numpy(np.concatenate([month_mark[insertion - label_len:insertion], future_mark])[None, ...])

    model_pred_len=int(runtime.get('model_prediction_months',pred_len))
    _, model = build_model_for_feature_count(len(features), seq_len, label_len, model_pred_len)
    model.load_state_dict(checkpoint["model_state_dict"])
    model = model.to(device).eval()
    with torch.no_grad():
        output = model(x.to(device), x_mark.to(device), dec_inp.to(device), y_mark.to(device))
    informer_scaled = output[:, -pred_len:, 0].cpu().numpy().reshape(-1)
    base_informer = informer_scaled * scaler.scale_[target_idx] + scaler.mean_[target_idx]
    upstream_correction = np.zeros(pred_len, dtype=float)
    upstream_corrected = base_informer + upstream_correction

    analog_df = raw.copy()
    analog_window=int(runtime.get('analog_history_window_months',seq_len))
    analog, similar = analog_forecast_for_start(
        analog_df,
        feature_cols=features,
        target_col="inflow",
        query_start=start,
        history_window=analog_window,
        forecast_horizon=pred_len,
        top_k=int(runtime.get("top_k_analogs", 3)),
        min_candidates=3,
        same_month_only=True,
        target_weight=float(runtime.get("analog_target_weight", 2.0)),
        )
    similar_history, similar_future = build_similar_process_detail_tables(
        analog_df,
        similar,
        feature_cols=features,
        target_col="inflow",
        history_window=analog_window,
        forecast_horizon=pred_len,
    )
    if not similar.empty:
        similar.to_csv(output_dir / "analog_similar_periods.csv", index=False, encoding="utf-8-sig")
    if not similar_history.empty:
        similar_history.to_csv(
            output_dir / "analog_similar_history.csv", index=False, encoding="utf-8-sig"
        )
    if not similar_future.empty:
        similar_future.to_csv(
            output_dir / "analog_similar_future_inflow.csv", index=False, encoding="utf-8-sig"
        )
    weight = float(station.get("informer_weight", 0.5))
    monthly_weights = station.get("informer_weight_by_month", {})
    if str(start.month) in monthly_weights:
        weight = float(monthly_weights[str(start.month)])
    if not 0 <= weight <= 1:
        raise ValueError("Informer 融合权重必须在 0 到 1 之间")
    corrected_raw = blend_forecasts(upstream_corrected, analog, weight)
    floors = build_seasonal_floor_matrix(
        original, "inflow", pd.DatetimeIndex([start]), pred_len,
        float(runtime.get("seasonal_floor_quantile", 0.05)), 5
    )[0]
    corrected = apply_seasonal_floor(corrected_raw[None, :], floors[None, :])[0]
    if not np.isfinite(corrected).all() or len(similar) < 3:
        raise ValueError('历史相似过程不足或最终预报无效')
    actual = np.full(pred_len, np.nan)
    actual_map = original.set_index("time")["inflow"]
    for index, target_time in enumerate(future_times):
        if target_time in actual_map.index:
            actual[index] = float(actual_map.loc[target_time])

    result = pd.DataFrame({
        "forecast_month": future_times.strftime("%Y-%m"),
        "actual_inflow": actual,
        "informer_forecast": base_informer,
        "upstream_correction": upstream_correction,
        "upstream_corrected_forecast": upstream_corrected,
        "analog_forecast": analog,
        "corrected_raw": corrected_raw,
        "seasonal_floor": floors,
        "corrected_forecast": corrected,
    })
    write_ranked_analog_outputs(similar, similar_future, output_dir, station, start)
    write_forecast_outputs(result, similar_future, output_dir, station, start)
    print(result.to_string(index=False, float_format=lambda value: f"{value:.3f}"))
