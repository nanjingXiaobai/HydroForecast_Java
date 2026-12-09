"""Configuration-driven prediction entry point for all stations."""

from __future__ import annotations

import argparse
import json
import os
import sys
from pathlib import Path

import numpy as np
import pandas as pd
import torch
from matplotlib import pyplot as plt
from torch.utils.data import DataLoader
from sklearn.preprocessing import StandardScaler

_HERE = Path(__file__).resolve().parent
_PREDICTION_ROOT = _HERE.parent
_TRAINING_COMMON = _PREDICTION_ROOT.parent / "模型训练" / "common"
for path in (_HERE, _TRAINING_COMMON):
    if str(path) not in sys.path:
        sys.path.insert(0, str(path))

from analog_correction import (
    AnalogConfig,
    analog_forecast_for_start,
    apply_seasonal_floor,
    blend_forecasts,
    build_seasonal_floor_matrix,
    build_similar_process_detail_tables,
    run_analog_correction,
)
from compare_factor_sets import FlexibleInformerDataset, build_model_for_feature_count
from station_data import read_monthly_series
from train import build_dec_inp
from upstream_correction import apply_upstream_correction


def _resolve(root: Path, value: str) -> str:
    path = Path(value)
    return str(path if path.is_absolute() else (root / path).resolve())


def _load_config(path: Path) -> dict:
    with path.open("r", encoding="utf-8") as handle:
        return json.load(handle)


def _validate_station(root: Path, station: dict, runtime: dict) -> None:
    required = ["station_id", "data_path", "model_weights", "feature_cols", "output_dir"]
    missing = [key for key in required if key not in station]
    if missing:
        raise ValueError(f"电站配置缺少字段: {', '.join(missing)}")
    data_path = _resolve(root, station["data_path"])
    model_path = _resolve(root, station["model_weights"])
    if runtime.get("fail_on_missing_data", True) and not os.path.isfile(data_path):
        raise FileNotFoundError(f"电站 {station['station_id']} 的数据文件不存在: {data_path}")
    if runtime.get("fail_on_missing_model", True) and not os.path.isfile(model_path):
        raise FileNotFoundError(f"电站 {station['station_id']} 的模型权重不存在: {model_path}")
    if "inflow" not in station["feature_cols"]:
        raise ValueError(f"电站 {station['station_id']} 的 feature_cols 必须包含 inflow")
    if station.get("use_upstream_flow", False):
        upstream_dir = Path(_resolve(root, station.get("upstream_dir", "")))
        for item in station.get("upstream_stations", []):
            upstream_path = upstream_dir / str(item["file_name"])
            if not upstream_path.is_file():
                raise FileNotFoundError(
                    f"电站 {station['station_id']} 的上游文件不存在: {upstream_path}"
                )
        correction = station.get("upstream_correction", {})
        if correction.get("enabled", False):
            for key in ("model_path", "metadata_path"):
                correction_path = Path(_resolve(root, correction[key]))
                if not correction_path.is_file():
                    raise FileNotFoundError(
                        f"电站 {station['station_id']} 的上游订正文件不存在: {correction_path}"
                    )


def _prepare_prediction_input(root: Path, station: dict, output_dir: Path) -> str:
    """Ensure configured upstream historical fields exist in prediction input."""
    data_path = Path(_resolve(root, station["data_path"]))
    if not station.get("use_upstream_flow", False):
        return str(data_path)
    frame = pd.read_csv(data_path)
    if "time" not in frame.columns:
        raise ValueError(f"预测输入必须包含 time 列: {data_path}")
    frame["time"] = pd.to_datetime(frame["time"])
    upstream_dir = Path(_resolve(root, station["upstream_dir"]))
    for item in station.get("upstream_stations", []):
        feature_name = str(item.get("feature_name", f"{item['station_id']}_outflow"))
        if feature_name in frame.columns:
            continue
        upstream = read_monthly_series(
            upstream_dir / str(item["file_name"]),
            str(item.get("value_column", "outflow")),
        ).rename(columns={str(item.get("value_column", "outflow")): feature_name})
        frame = frame.merge(upstream, on="time", how="left", validate="one_to_one")
    runtime_path = output_dir / "runtime_input_with_upstream.csv"
    frame.sort_values("time").to_csv(runtime_path, index=False, encoding="utf-8-sig")
    return str(runtime_path)


def _single_forecast(root: Path, station: dict, runtime: dict, forecast_start: str) -> None:
    random_seed = int(runtime.get("random_seed", 42))
    np.random.seed(random_seed)
    torch.manual_seed(random_seed)
    if torch.cuda.is_available():
        torch.cuda.manual_seed_all(random_seed)
    model_path = _resolve(root, station["model_weights"])
    output_dir = Path(_resolve(root, station["output_dir"]))
    output_dir.mkdir(parents=True, exist_ok=True)
    data_path = _prepare_prediction_input(root, station, output_dir)
    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    checkpoint = torch.load(model_path, map_location=device, weights_only=False)
    trained_features = checkpoint.get("feature_cols")
    features = list(trained_features or station["feature_cols"])
    seq_len = int(runtime.get("history_window_months", 24))
    label_len = int(runtime.get("label_window_months", 12))
    pred_len = int(runtime.get("forecast_horizon_months", 12))
    requested_start = pd.Timestamp(forecast_start)
    # Monthly input data is indexed by month start. Treat a month-end
    # issue time such as 2020-09-30 as forecasting from the next month.
    start = (
        requested_start.to_period("M").to_timestamp()
        if requested_start.day == 1
        else (requested_start.to_period("M") + 1).to_timestamp()
    )
    if start != requested_start:
        print(f"起报日期 {requested_start:%Y-%m-%d} 按月末起报处理，有效首个预报月份: {start:%Y-%m}")

    raw = pd.read_csv(data_path)
    raw["time"] = pd.to_datetime(raw["time"])
    raw = raw.sort_values("time").reset_index(drop=True)
    if any(column not in raw.columns for column in features):
        missing = [column for column in features if column not in raw.columns]
        raise ValueError(f"电站 {station['station_id']} 输入数据缺少列: {missing}")
    original = raw.copy()
    times = pd.DatetimeIndex(raw["time"])
    insertion = int(times.searchsorted(start))
    if insertion < seq_len:
        raise ValueError(f"电站 {station['station_id']} 在 {start:%Y-%m} 前不足 {seq_len} 个月历史数据")
    if start not in times:
        placeholder = {column: np.nan for column in raw.columns}
        placeholder["time"] = start
        raw = pd.concat([raw.iloc[:insertion], pd.DataFrame([placeholder]), raw.iloc[insertion:]], ignore_index=True)
        times = pd.DatetimeIndex(raw["time"])
        insertion = int(np.flatnonzero(times == start)[0])

    dataset = FlexibleInformerDataset(
        data_path, seq_len, label_len, pred_len, set_type="train", feature_cols=features
    )
    scaler = dataset.scaler
    if scaler is None:
        raise RuntimeError("训练集标准化器未生成")
    values = raw[features].to_numpy(dtype=float)
    scaled = scaler.transform(values).astype(np.float32)
    if not np.isfinite(scaled[insertion - seq_len:insertion]).all():
        raise ValueError(f"电站 {station['station_id']} 起报窗口存在缺失值")

    x = torch.from_numpy(scaled[insertion - seq_len:insertion][None, ...])
    decoder_history = torch.from_numpy(scaled[insertion - label_len:insertion][None, ...])
    decoder_future = torch.zeros((1, pred_len, len(features)), dtype=torch.float32)
    dec_inp = torch.cat([decoder_history, decoder_future], dim=1)
    month_mark = ((times.month.to_numpy(dtype=np.float32) - 1.0) / 11.0).reshape(-1, 1)
    x_mark = torch.from_numpy(month_mark[insertion - seq_len:insertion][None, ...])
    future_times = pd.date_range(start, periods=pred_len, freq="MS")
    future_mark = ((future_times.month.to_numpy(dtype=np.float32) - 1.0) / 11.0).reshape(-1, 1)
    y_mark = torch.from_numpy(np.concatenate([month_mark[insertion - label_len:insertion], future_mark])[None, ...])

    _, model = build_model_for_feature_count(len(features), seq_len, label_len, pred_len)
    model.load_state_dict(checkpoint["model_state_dict"])
    model = model.to(device).eval()
    with torch.no_grad():
        output = model(x.to(device), x_mark.to(device), dec_inp.to(device), y_mark.to(device))
    target_idx = features.index("inflow")
    informer_scaled = output[:, -pred_len:, 0].cpu().numpy().reshape(-1)
    base_informer = informer_scaled * scaler.scale_[target_idx] + scaler.mean_[target_idx]
    upstream_correction = np.zeros(pred_len, dtype=float)
    correction_config = station.get("upstream_correction", {})
    if correction_config.get("enabled", False):
        upstream_correction = apply_upstream_correction(
            raw,
            start,
            base_informer,
            _resolve(root, correction_config["model_path"]),
            _resolve(root, correction_config["metadata_path"]),
        )
    upstream_corrected = base_informer + upstream_correction

    analog_df = raw.copy()
    analog, similar = analog_forecast_for_start(
        analog_df,
        feature_cols=features,
        target_col="inflow",
        query_start=start,
        history_window=seq_len,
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
        history_window=seq_len,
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
    corrected_raw = blend_forecasts(upstream_corrected, analog, weight)
    floors = build_seasonal_floor_matrix(
        original, "inflow", pd.DatetimeIndex([start]), pred_len,
        float(runtime.get("seasonal_floor_quantile", 0.05)), 5
    )[0]
    corrected = apply_seasonal_floor(corrected_raw[None, :], floors[None, :])[0]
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
    result.to_csv(output_dir / "forecast_prediction.csv", index=False, encoding="utf-8-sig")
    plt.rcParams["font.sans-serif"] = ["Microsoft YaHei", "SimHei", "Arial"]
    plt.rcParams["axes.unicode_minus"] = False
    fig, ax = plt.subplots(figsize=(12, 6.5), dpi=160)
    if np.isfinite(actual).any():
        ax.plot(result["forecast_month"], actual, marker="o", linewidth=2.4, label="实测入库流量")
    ax.plot(result["forecast_month"], corrected, marker="o", linewidth=2.4, label="最终订正预报")
    ax.plot(result["forecast_month"], base_informer, linestyle="--", linewidth=1.2, label="基础 Informer 预报")
    if correction_config.get("enabled", False):
        ax.plot(result["forecast_month"], upstream_corrected, linestyle=":", linewidth=1.8, label="上游订正后预报")
    ax.set_title(f"{station.get('station_name', station['station_id'])}：{start:%Y-%m} 起报未来 {pred_len} 个月")
    ax.set_xlabel("预报月份")
    ax.set_ylabel("入库流量")
    ax.grid(True, linestyle="--", alpha=0.3)
    ax.legend(frameon=False)
    ax.tick_params(axis="x", rotation=45)
    fig.tight_layout()
    fig.savefig(output_dir / "forecast_prediction.png", bbox_inches="tight")
    plt.close(fig)

    if not similar_future.empty:
        comparison_fig, comparison_ax = plt.subplots(figsize=(12, 6.5), dpi=160)
        for rank, group in similar_future.groupby("rank", sort=True):
            group = group.sort_values("forecast_step")
            analog_start = str(group["analog_start"].iloc[0])
            comparison_ax.plot(
                result["forecast_month"],
                group["inflow"].to_numpy(dtype=float),
                marker="o",
                linewidth=1.5,
                alpha=0.75,
                label=f"相似过程 {analog_start}",
            )
        comparison_ax.plot(
            result["forecast_month"],
            corrected,
            marker="o",
            linewidth=2.8,
            color="black",
            label="最终模型预报",
        )
        if np.isfinite(actual).any():
            comparison_ax.plot(
                result["forecast_month"],
                actual,
                marker="x",
                linestyle="--",
                linewidth=1.8,
                color="tab:red",
                label="该时段实测入库流量",
            )
        comparison_ax.set_title(
            f"{station.get('station_name', station['station_id'])}：相似过程与最终模型预报对比"
        )
        comparison_ax.set_xlabel("预报月份")
        comparison_ax.set_ylabel("入库流量")
        comparison_ax.grid(True, linestyle="--", alpha=0.3)
        comparison_ax.legend(frameon=False)
        comparison_ax.tick_params(axis="x", rotation=45)
        comparison_fig.tight_layout()
        comparison_fig.savefig(
            output_dir / "analog_similar_future_comparison.png",
            bbox_inches="tight",
        )
        plt.close(comparison_fig)
    print(result.to_string(index=False, float_format=lambda value: f"{value:.3f}"))


def run(config_path: str) -> None:
    config_file = Path(config_path).resolve()
    prediction_root = config_file.parent
    config = _load_config(config_file)
    runtime = config.get("runtime", {})
    enabled = [station for station in config.get("stations", []) if station.get("enabled", False)]
    if not enabled:
        raise ValueError("配置文件中没有启用任何电站")

    print(f"统一起报时间: {config.get('forecast_start', '未设置')}")
    print(f"参与预测电站: {', '.join(item['station_id'] for item in enabled)}")
    for station in enabled:
        _validate_station(prediction_root, station, runtime)

    for station in enabled:
        station_id = station["station_id"]
        print(f"\n开始预测: {station_id}（{station.get('station_name', station_id)}）")
        cfg = AnalogConfig(
            data_path=_resolve(prediction_root, station["data_path"]),
            checkpoint_path=_resolve(prediction_root, station["model_weights"]),
            output_dir=_resolve(prediction_root, station["output_dir"]),
            feature_cols=tuple(station["feature_cols"]),
            seq_len=int(runtime.get("history_window_months", 24)),
            label_len=int(runtime.get("label_window_months", 12)),
            pred_len=int(runtime.get("forecast_horizon_months", 12)),
            top_k=int(runtime.get("top_k_analogs", 5)),
            target_weight=float(runtime.get("analog_target_weight", 2.0)),
            weight_step=float(runtime.get("blend_weight_step", 0.05)),
            seasonal_floor_quantile=float(runtime.get("seasonal_floor_quantile", 0.05)),
        )
        if config.get("mode", "single_forecast") == "backtest":
            result = run_analog_correction(cfg)
            print(result["metrics"].to_string(index=False))
        else:
            _single_forecast(prediction_root, station, runtime, config["forecast_start"])


def main() -> None:
    parser = argparse.ArgumentParser(description="按 JSON 配置执行多电站中长期径流预测")
    parser.add_argument("--config", default=str(_PREDICTION_ROOT / "forecast_config.json"))
    args = parser.parse_args()
    run(args.config)


if __name__ == "__main__":
    main()
