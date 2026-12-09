"""Train and apply upstream-flow residual correction for downstream stations."""

from __future__ import annotations

import json
from pathlib import Path

import joblib
import numpy as np
import pandas as pd
import torch
from sklearn.ensemble import RandomForestRegressor
from sklearn.metrics import mean_absolute_error, mean_squared_error

from adaptive_factor_selection import nse, pbias, safe_corr
from compare_factor_sets import FlexibleInformerDataset, build_model_for_feature_count


def _load_frame(path: str | Path) -> pd.DataFrame:
    frame = pd.read_csv(path)
    frame["time"] = pd.to_datetime(frame["time"])
    return frame.sort_values("time").drop_duplicates("time").reset_index(drop=True)


def _base_forecasts(
    data_path: str | Path,
    checkpoint_path: str | Path,
    start_time: pd.Timestamp,
    history_window: int,
    forecast_horizon: int,
) -> tuple[pd.DataFrame, list[str], object]:
    frame = _load_frame(data_path)
    checkpoint = torch.load(checkpoint_path, map_location="cpu", weights_only=False)
    feature_cols = list(checkpoint["feature_cols"])
    dataset = FlexibleInformerDataset(
        str(data_path), history_window, history_window, forecast_horizon,
        set_type="train", feature_cols=feature_cols,
    )
    scaler = dataset.scaler
    _, model = build_model_for_feature_count(
        len(feature_cols), history_window, history_window, forecast_horizon
    )
    model.load_state_dict(checkpoint["model_state_dict"])
    model.eval()
    values = frame[feature_cols].to_numpy(dtype=float)
    scaled = scaler.transform(values).astype(np.float32)
    times = pd.DatetimeIndex(frame["time"])
    target_idx = feature_cols.index("inflow")
    rows: list[dict] = []
    with torch.no_grad():
        for index, start in enumerate(times):
            if start < start_time or index < history_window or index + forecast_horizon > len(frame):
                continue
            history = scaled[index - history_window:index]
            future_target = frame["inflow"].iloc[index:index + forecast_horizon].to_numpy(dtype=float)
            if not np.isfinite(history).all() or not np.isfinite(future_target).all():
                continue
            x = torch.from_numpy(history[None, ...])
            decoder_history = torch.from_numpy(scaled[index - history_window:index][None, ...])
            decoder_future = torch.zeros((1, forecast_horizon, len(feature_cols)), dtype=torch.float32)
            dec_inp = torch.cat([decoder_history, decoder_future], dim=1)
            marks = ((times.month.to_numpy(dtype=np.float32) - 1.0) / 11.0).reshape(-1, 1)
            x_mark = torch.from_numpy(marks[index - history_window:index][None, ...])
            future_times = pd.date_range(start, periods=forecast_horizon, freq="MS")
            future_marks = ((future_times.month.to_numpy(dtype=np.float32) - 1.0) / 11.0).reshape(-1, 1)
            y_mark = torch.from_numpy(np.concatenate([marks[index - history_window:index], future_marks])[None, ...])
            output = model(x, x_mark, dec_inp, y_mark)
            predicted = output[:, -forecast_horizon:, 0].numpy().reshape(-1)
            predicted = predicted * scaler.scale_[target_idx] + scaler.mean_[target_idx]
            rows.append({
                "forecast_start": start,
                "actual": future_target,
                "base_forecast": predicted,
                "index": index,
            })
    return pd.DataFrame(rows), feature_cols, frame


def _build_features(
    frame: pd.DataFrame,
    event: pd.Series,
    base_feature_cols: list[str],
    upstream_columns: list[str],
    history_window: int,
    forecast_horizon: int,
) -> np.ndarray | None:
    index = int(event["index"])
    history_cols = ["inflow", *upstream_columns, *[c for c in base_feature_cols if c != "inflow"]]
    history = frame.iloc[index - history_window:index][history_cols].to_numpy(dtype=float)
    if not np.isfinite(history).all() or not np.isfinite(event["base_forecast"]).all():
        return None
    return np.concatenate([event["base_forecast"], history.reshape(-1)])


def train_upstream_correction(
    data_path: str | Path,
    checkpoint_path: str | Path,
    upstream_dir: str | Path,
    upstream_stations: list[dict],
    model_path: str | Path,
    metadata_path: str | Path,
    report_path: str | Path,
    history_window: int = 12,
    forecast_horizon: int = 12,
) -> dict[str, object]:
    frame = _load_frame(data_path)
    upstream_columns: list[str] = []
    for item in upstream_stations:
        source = _load_frame(Path(upstream_dir) / str(item["file_name"]))
        value_column = str(item.get("value_column", "outflow"))
        feature_name = str(item.get("feature_name", f"{item['station_id']}_outflow"))
        if feature_name in frame.columns:
            upstream_columns.append(feature_name)
            continue
        source = source[["time", value_column]].rename(columns={value_column: feature_name})
        frame = frame.merge(source, on="time", how="left", validate="one_to_one")
        upstream_columns.append(feature_name)

    start_time = pd.Timestamp(frame.loc[frame[upstream_columns].notna().all(axis=1), "time"].min())
    events, base_features, _ = _base_forecasts(
        data_path, checkpoint_path, start_time, history_window, forecast_horizon
    )
    samples: list[np.ndarray] = []
    targets: list[np.ndarray] = []
    base_predictions: list[np.ndarray] = []
    starts: list[pd.Timestamp] = []
    for _, event in events.iterrows():
        features = _build_features(frame, event, base_features, upstream_columns, history_window, forecast_horizon)
        if features is None:
            continue
        samples.append(features)
        targets.append(np.asarray(event["actual"]) - np.asarray(event["base_forecast"]))
        base_predictions.append(np.asarray(event["base_forecast"], dtype=float))
        starts.append(pd.Timestamp(event["forecast_start"]))
    if len(samples) < 12:
        raise ValueError("上游重叠期有效订正样本不足，至少需要 12 个起报样本")

    x = np.vstack(samples)
    y = np.vstack(targets)
    base_predictions = np.vstack(base_predictions)
    n = len(x)
    train_end = max(1, int(n * 0.7))
    val_end = max(train_end + 1, int(n * 0.85))
    val_end = min(val_end, n)
    model = RandomForestRegressor(
        n_estimators=200, max_depth=8, min_samples_leaf=2,
        random_state=42, n_jobs=-1,
    )
    model.fit(x[:train_end], y[:train_end])
    val_pred = model.predict(x[train_end:val_end]) if val_end > train_end else np.empty((0, forecast_horizon))
    test_pred = model.predict(x[val_end:]) if n > val_end else np.empty((0, forecast_horizon))

    def evaluate(offset: int, prediction: np.ndarray) -> dict[str, float]:
        actual = y[offset:offset + len(prediction)]
        base = base_predictions[offset:offset + len(prediction)]
        corrected = base + prediction
        actual_inflow = actual + base
        return {
            "nse_base": nse(actual_inflow.reshape(-1), base.reshape(-1)),
            "nse_corrected": nse(actual_inflow.reshape(-1), corrected.reshape(-1)),
            "rmse_base": float(np.sqrt(mean_squared_error(actual_inflow.reshape(-1), base.reshape(-1)))),
            "rmse_corrected": float(np.sqrt(mean_squared_error(actual_inflow.reshape(-1), corrected.reshape(-1)))),
            "mae_base": float(mean_absolute_error(actual_inflow.reshape(-1), base.reshape(-1))),
            "mae_corrected": float(mean_absolute_error(actual_inflow.reshape(-1), corrected.reshape(-1))),
        }

    metrics = {"val": evaluate(train_end, val_pred), "test": evaluate(val_end, test_pred)}
    model_path = Path(model_path)
    metadata_path = Path(metadata_path)
    report_path = Path(report_path)
    model_path.parent.mkdir(parents=True, exist_ok=True)
    joblib.dump(model, model_path)
    metadata = {
        "history_window": history_window,
        "forecast_horizon": forecast_horizon,
        "base_feature_cols": base_features,
        "upstream_columns": upstream_columns,
        "feature_count": int(x.shape[1]),
        "overlap_start": starts[0].strftime("%Y-%m"),
        "overlap_end": starts[-1].strftime("%Y-%m"),
        "sample_count": int(n),
        "metrics": metrics,
    }
    metadata_path.write_text(json.dumps(metadata, ensure_ascii=False, indent=2), encoding="utf-8")
    report_path.write_text(
        "# 上游出库流量影响订正报告\n\n"
        f"- 有效重叠起报样本：`{n}`\n"
        f"- 上游输入：`{', '.join(upstream_columns)}`\n"
        f"- 基础模型输入：`{', '.join(base_features)}`\n\n"
        f"## 验证期\n\n`{json.dumps(metrics['val'], ensure_ascii=False, indent=2)}`\n\n"
        f"## 测试期\n\n`{json.dumps(metrics['test'], ensure_ascii=False, indent=2)}`\n",
        encoding="utf-8",
    )
    return metadata


def apply_upstream_correction(
    frame: pd.DataFrame,
    query_start: pd.Timestamp,
    base_forecast: np.ndarray,
    model_path: str | Path,
    metadata_path: str | Path,
) -> np.ndarray:
    metadata = json.loads(Path(metadata_path).read_text(encoding="utf-8"))
    history_window = int(metadata["history_window"])
    times = pd.DatetimeIndex(frame["time"])
    matches = np.flatnonzero(times == query_start)
    if len(matches) != 1:
        raise ValueError(f"上游订正起报时间不存在或重复: {query_start}")
    index = int(matches[0])
    history_cols = ["inflow", *metadata["upstream_columns"], *[c for c in metadata["base_feature_cols"] if c != "inflow"]]
    history = frame.iloc[index - history_window:index][history_cols].to_numpy(dtype=float)
    if not np.isfinite(history).all():
        raise ValueError("上游订正所需的起报前历史窗口存在缺失值")
    features = np.concatenate([np.asarray(base_forecast, dtype=float), history.reshape(-1)])[None, :]
    model = joblib.load(model_path)
    return np.asarray(model.predict(features)[0], dtype=float)
