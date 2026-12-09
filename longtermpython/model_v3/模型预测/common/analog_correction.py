"""
Analog-period post-processing for Informer inflow forecasts.

The module keeps the trained Informer unchanged. For each forecast start it
finds historical starts from the same calendar month, builds an analog forecast
from their observed future 12-month inflow, and learns a validation-period
blend weight for post-processing.
"""

from __future__ import annotations

import argparse
import os
import sys
import time
from dataclasses import dataclass

import numpy as np
import pandas as pd
import torch
from sklearn.preprocessing import StandardScaler
from torch.utils.data import DataLoader

_SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if _SCRIPT_DIR not in sys.path:
    sys.path.insert(0, _SCRIPT_DIR)

_TRAINING_COMMON = os.path.abspath(
    os.path.join(_SCRIPT_DIR, "..", "..", "模型训练", "common")
)
if _TRAINING_COMMON not in sys.path:
    sys.path.insert(0, _TRAINING_COMMON)

from adaptive_factor_selection import (
    dataframe_to_markdown_table,
    forecast_event_metric_table,
    forecast_event_metrics,
    summarize_event_metrics_by_start_month,
)
from compare_factor_sets import (
    FlexibleInformerDataset,
    build_model_for_feature_count,
    collect_real_prediction_events,
)


def log(message: str) -> None:
    print(f"[{time.strftime('%H:%M:%S')}] {message}")


@dataclass
class AnalogConfig:
    data_path: str = os.path.join("factor_murong", "adaptive_reduced_candidate_series_clean.csv")
    checkpoint_path: str = os.path.join("model_murong", "informer_proxy_top2_a51_a25_a50_compare.pth")
    output_dir: str = os.path.join("result_murong", "analog_correction")
    feature_cols: tuple[str, ...] = ("inflow", "A51", "A25", "A50")
    target_col: str = "inflow"
    seq_len: int = 12
    label_len: int = 12
    pred_len: int = 12
    batch_size: int = 32
    top_k: int = 5
    min_candidates: int = 3
    same_month_only: bool = True
    target_weight: float = 2.0
    weight_step: float = 0.05
    seasonal_floor_quantile: float = 0.05
    min_floor_samples: int = 5


def _resolve(path: str) -> str:
    return path if os.path.isabs(path) else os.path.join(_SCRIPT_DIR, path)


def _month_delta(start: pd.Timestamp, end: pd.Timestamp) -> int:
    return (end.year - start.year) * 12 + (end.month - start.month)


def candidate_start_indices(
    times: pd.DatetimeIndex,
    query_start: pd.Timestamp,
    history_window: int,
    forecast_horizon: int,
    same_month_only: bool = True,
) -> list[int]:
    indices: list[int] = []
    for idx, candidate_start in enumerate(times):
        if idx < history_window:
            continue
        if idx + forecast_horizon > len(times):
            continue
        if same_month_only and candidate_start.month != query_start.month:
            continue
        # The analog future sequence must be fully known at query_start.
        if _month_delta(candidate_start, query_start) < forecast_horizon:
            continue
        indices.append(idx)
    return indices


def _history_matrix(
    values: np.ndarray,
    start_indices: list[int],
    history_window: int,
) -> np.ndarray:
    return np.vstack([
        values[idx - history_window : idx].reshape(-1)
        for idx in start_indices
    ])


def analog_forecast_for_start(
    df: pd.DataFrame,
    feature_cols: list[str],
    target_col: str,
    query_start: pd.Timestamp,
    history_window: int,
    forecast_horizon: int,
    top_k: int,
    min_candidates: int,
    same_month_only: bool = True,
    target_weight: float = 1.0,
) -> tuple[np.ndarray, pd.DataFrame]:
    if target_weight <= 0:
        raise ValueError("target_weight must be greater than 0")
    if target_col not in feature_cols:
        raise ValueError(f"target_col must be included in feature_cols: {target_col}")
    times = pd.DatetimeIndex(df["time"])
    matches = np.flatnonzero(times == query_start)
    if len(matches) != 1:
        raise ValueError(f"query_start not found or duplicated: {query_start}")
    query_idx = int(matches[0])
    if query_idx < history_window:
        raise ValueError("query_start does not have enough history")

    candidate_indices = candidate_start_indices(
        times,
        query_start=query_start,
        history_window=history_window,
        forecast_horizon=forecast_horizon,
        same_month_only=same_month_only,
    )
    if len(candidate_indices) < min_candidates:
        return np.full(forecast_horizon, np.nan), pd.DataFrame()

    values = df[feature_cols].to_numpy(dtype=float)
    candidate_histories = _history_matrix(values, candidate_indices, history_window)
    query_history = values[query_idx - history_window : query_idx].reshape(1, -1)
    scaler = StandardScaler()
    scaler.fit(candidate_histories)
    candidate_scaled = scaler.transform(candidate_histories)
    query_scaled = scaler.transform(query_history)[0]
    # Standardized dimensions are equal by default. Increase the target-column
    # dimensions so inflow contributes more strongly to analog distance.
    target_idx = feature_cols.index(target_col)
    dimension_weights = np.ones(candidate_scaled.shape[1], dtype=float)
    dimension_weights[target_idx :: len(feature_cols)] = float(target_weight)
    candidate_scaled = candidate_scaled * dimension_weights
    query_scaled = query_scaled * dimension_weights
    distances = np.linalg.norm(candidate_scaled - query_scaled, axis=1)
    order = np.argsort(distances)[: min(top_k, len(candidate_indices))]
    selected_indices = [candidate_indices[i] for i in order]
    selected_distances = distances[order]
    scale = np.median(selected_distances)
    if not np.isfinite(scale) or scale <= 1e-12:
        weights = np.full(len(selected_indices), 1.0 / len(selected_indices))
    else:
        raw_weights = np.exp(-selected_distances / scale)
        weights = raw_weights / raw_weights.sum()

    target_values = df[target_col].to_numpy(dtype=float)
    futures = np.vstack([
        target_values[idx : idx + forecast_horizon]
        for idx in selected_indices
    ])
    analog = np.sum(futures * weights[:, None], axis=0)
    similar_rows = []
    for rank, (idx, distance, weight) in enumerate(zip(selected_indices, selected_distances, weights), start=1):
        similar_rows.append(
            {
                "query_start": query_start.strftime("%Y-%m"),
                "rank": rank,
                "analog_start": times[idx].strftime("%Y-%m"),
                "distance": float(distance),
                "weight": float(weight),
            }
        )
    return analog, pd.DataFrame(similar_rows)


def build_analog_forecasts(
    df: pd.DataFrame,
    feature_cols: list[str],
    target_col: str,
    forecast_starts: pd.DatetimeIndex,
    history_window: int,
    forecast_horizon: int,
    top_k: int,
    min_candidates: int,
    same_month_only: bool = True,
    target_weight: float = 1.0,
) -> tuple[np.ndarray, pd.DataFrame]:
    analog_rows: list[np.ndarray] = []
    similar_frames: list[pd.DataFrame] = []
    for start in forecast_starts:
        analog, similar = analog_forecast_for_start(
            df,
            feature_cols=feature_cols,
            target_col=target_col,
            query_start=pd.Timestamp(start),
            history_window=history_window,
            forecast_horizon=forecast_horizon,
            top_k=top_k,
            min_candidates=min_candidates,
            same_month_only=same_month_only,
            target_weight=target_weight,
        )
        analog_rows.append(analog)
        if not similar.empty:
            similar_frames.append(similar)
    similar_df = pd.concat(similar_frames, ignore_index=True) if similar_frames else pd.DataFrame()
    return np.vstack(analog_rows), similar_df


def build_similar_process_detail_tables(
    df: pd.DataFrame,
    similar: pd.DataFrame,
    feature_cols: list[str],
    target_col: str,
    history_window: int,
    forecast_horizon: int,
) -> tuple[pd.DataFrame, pd.DataFrame]:
    """Expand selected analog starts into frontend-ready history and future tables."""
    if similar.empty:
        return pd.DataFrame(), pd.DataFrame()

    frame = df.copy()
    frame["time"] = pd.to_datetime(frame["time"])
    frame = frame.sort_values("time").set_index("time")
    history_rows: list[dict[str, object]] = []
    future_rows: list[dict[str, object]] = []
    for item in similar.to_dict("records"):
        analog_start = pd.Timestamp(item["analog_start"])
        history_times = pd.date_range(
            analog_start - pd.DateOffset(months=history_window),
            periods=history_window,
            freq="MS",
        )
        future_times = pd.date_range(analog_start, periods=forecast_horizon, freq="MS")
        base = {
            "query_start": item["query_start"],
            "rank": int(item["rank"]),
            "analog_start": item["analog_start"],
            "distance": float(item["distance"]),
            "weight": float(item["weight"]),
        }
        for step, timestamp in enumerate(history_times, start=1):
            row = {**base, "history_step": step, "history_month": timestamp.strftime("%Y-%m")}
            if timestamp in frame.index:
                row.update({column: frame.at[timestamp, column] for column in feature_cols})
            else:
                row.update({column: np.nan for column in feature_cols})
            history_rows.append(row)
        for step, timestamp in enumerate(future_times, start=1):
            row = {
                **base,
                "forecast_step": step,
                "forecast_month": timestamp.strftime("%Y-%m"),
                target_col: float(frame.at[timestamp, target_col]) if timestamp in frame.index else np.nan,
            }
            future_rows.append(row)
    return pd.DataFrame(history_rows), pd.DataFrame(future_rows)


def blend_forecasts(informer: np.ndarray, analog: np.ndarray, informer_weight: float) -> np.ndarray:
    return informer_weight * informer + (1.0 - informer_weight) * analog


def build_seasonal_floor_matrix(
    df: pd.DataFrame,
    target_col: str,
    forecast_starts: pd.DatetimeIndex,
    forecast_horizon: int,
    quantile: float,
    min_samples: int,
) -> np.ndarray:
    if quantile < 0.0 or quantile > 1.0:
        raise ValueError("seasonal floor quantile must be in [0, 1]")
    times = pd.to_datetime(df["time"])
    target_values = df[target_col].to_numpy(dtype=float)
    floors = np.full((len(forecast_starts), forecast_horizon), np.nan, dtype=float)
    for i, start in enumerate(pd.DatetimeIndex(forecast_starts)):
        for h in range(forecast_horizon):
            target_time = pd.Timestamp(start) + pd.DateOffset(months=h)
            mask = (times < start) & (times.dt.month == target_time.month)
            history = target_values[mask.to_numpy()]
            history = history[np.isfinite(history)]
            if len(history) >= min_samples:
                floors[i, h] = float(np.quantile(history, quantile))
    return floors


def apply_seasonal_floor(predictions: np.ndarray, floors: np.ndarray) -> np.ndarray:
    if predictions.shape != floors.shape:
        raise ValueError("predictions and floors must have the same shape")
    corrected = predictions.copy()
    valid_floor = np.isfinite(floors)
    corrected[valid_floor] = np.maximum(corrected[valid_floor], floors[valid_floor])
    return corrected


def optimize_blend_weight(
    actual: np.ndarray,
    informer: np.ndarray,
    analog: np.ndarray,
    starts: pd.DatetimeIndex,
    step: float,
    seasonal_floors: np.ndarray | None = None,
) -> tuple[float, pd.DataFrame]:
    weights = np.round(np.arange(0.0, 1.0 + step / 2.0, step), 10)
    rows = []
    valid_mask = np.isfinite(analog).all(axis=1)
    for weight in weights:
        corrected = blend_forecasts(informer[valid_mask], analog[valid_mask], float(weight))
        if seasonal_floors is not None:
            corrected = apply_seasonal_floor(corrected, seasonal_floors[valid_mask])
        metrics = forecast_event_metrics(actual[valid_mask], corrected, starts[valid_mask])
        rows.append({"informer_weight": float(weight), **metrics})
    results = pd.DataFrame(rows).sort_values(
        ["nse", "rmse", "mae", "abs_pbias_worst"],
        ascending=[False, True, True, True],
    ).reset_index(drop=True)
    return float(results.iloc[0]["informer_weight"]), results


def load_informer_predictions(cfg: AnalogConfig) -> dict[str, object]:
    data_path = _resolve(cfg.data_path)
    checkpoint_path = _resolve(cfg.checkpoint_path)
    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    train_set = FlexibleInformerDataset(
        data_path,
        cfg.seq_len,
        cfg.label_len,
        cfg.pred_len,
        set_type="train",
        feature_cols=list(cfg.feature_cols),
    )
    val_set = FlexibleInformerDataset(
        data_path,
        cfg.seq_len,
        cfg.label_len,
        cfg.pred_len,
        set_type="val",
        scaler=train_set.scaler,
        feature_cols=train_set.feature_cols,
    )
    test_set = FlexibleInformerDataset(
        data_path,
        cfg.seq_len,
        cfg.label_len,
        cfg.pred_len,
        set_type="test",
        scaler=train_set.scaler,
        feature_cols=train_set.feature_cols,
    )
    _, model = build_model_for_feature_count(len(train_set.feature_cols), cfg.seq_len, cfg.label_len, cfg.pred_len)
    model = model.to(device)
    checkpoint = torch.load(checkpoint_path, map_location=device, weights_only=False)
    model.load_state_dict(checkpoint["model_state_dict"])
    target_idx = train_set.feature_cols.index(cfg.target_col)

    outputs = {}
    for split, dataset in [("val", val_set), ("test", test_set)]:
        loader = DataLoader(dataset, batch_size=cfg.batch_size, shuffle=False, drop_last=False)
        actual, informer = collect_real_prediction_events(
            model,
            loader,
            device,
            cfg.label_len,
            cfg.pred_len,
            target_idx,
            train_set.scaler,
        )
        outputs[split] = {
            "actual": actual,
            "informer": informer,
            "starts": dataset.forecast_start_times(),
        }
    return outputs


def _prediction_event_rows(
    split: str,
    starts: pd.DatetimeIndex,
    actual: np.ndarray,
    informer: np.ndarray,
    analog: np.ndarray,
    corrected_raw: np.ndarray,
    corrected: np.ndarray,
    seasonal_floors: np.ndarray,
) -> pd.DataFrame:
    rows = []
    for i, start in enumerate(starts):
        row = {"split": split, "forecast_start": pd.Timestamp(start).strftime("%Y-%m")}
        for h in range(actual.shape[1]):
            month = h + 1
            row[f"actual_m{month}"] = actual[i, h]
            row[f"informer_m{month}"] = informer[i, h]
            row[f"analog_m{month}"] = analog[i, h]
            row[f"corrected_raw_m{month}"] = corrected_raw[i, h]
            row[f"seasonal_floor_m{month}"] = seasonal_floors[i, h]
            row[f"corrected_m{month}"] = corrected[i, h]
        rows.append(row)
    return pd.DataFrame(rows)


def run_analog_correction(cfg: AnalogConfig) -> dict[str, object]:
    output_dir = _resolve(cfg.output_dir)
    os.makedirs(output_dir, exist_ok=True)
    data_path = _resolve(cfg.data_path)
    df = pd.read_csv(data_path)
    df["time"] = pd.to_datetime(df["time"])
    df = df.sort_values("time").reset_index(drop=True)

    log("加载 Informer 验证期和测试期预测...")
    predictions = load_informer_predictions(cfg)
    similar_frames: list[pd.DataFrame] = []
    split_results: dict[str, dict[str, object]] = {}
    for split in ["val", "test"]:
        starts = predictions[split]["starts"]
        analog, similar = build_analog_forecasts(
            df,
            feature_cols=list(cfg.feature_cols),
            target_col=cfg.target_col,
            forecast_starts=starts,
            history_window=cfg.seq_len,
            forecast_horizon=cfg.pred_len,
            top_k=cfg.top_k,
            min_candidates=cfg.min_candidates,
            same_month_only=cfg.same_month_only,
            target_weight=cfg.target_weight,
        )
        if not similar.empty:
            similar.insert(0, "split", split)
            similar_frames.append(similar)
        seasonal_floors = build_seasonal_floor_matrix(
            df,
            target_col=cfg.target_col,
            forecast_starts=starts,
            forecast_horizon=cfg.pred_len,
            quantile=cfg.seasonal_floor_quantile,
            min_samples=cfg.min_floor_samples,
        )
        split_results[split] = {"analog": analog, "seasonal_floors": seasonal_floors}

    val = predictions["val"]
    best_weight, weight_search = optimize_blend_weight(
        val["actual"],
        val["informer"],
        split_results["val"]["analog"],
        val["starts"],
        step=cfg.weight_step,
        seasonal_floors=split_results["val"]["seasonal_floors"],
    )
    log(f"验证期最佳 Informer 融合权重: {best_weight:.2f}")

    metric_rows = []
    event_frames = []
    month_frames = []
    prediction_frames = []
    for split in ["val", "test"]:
        actual = predictions[split]["actual"]
        informer = predictions[split]["informer"]
        analog = split_results[split]["analog"]
        seasonal_floors = split_results[split]["seasonal_floors"]
        starts = predictions[split]["starts"]
        valid_mask = np.isfinite(analog).all(axis=1)
        corrected_raw = np.full_like(informer, np.nan)
        corrected = np.full_like(informer, np.nan)
        corrected_raw[valid_mask] = blend_forecasts(informer[valid_mask], analog[valid_mask], best_weight)
        corrected[valid_mask] = apply_seasonal_floor(
            corrected_raw[valid_mask],
            seasonal_floors[valid_mask],
        )
        for method, pred in [
            ("informer", informer),
            ("analog", analog),
            ("corrected_raw", corrected_raw),
            ("corrected", corrected),
        ]:
            pred_valid = pred[valid_mask]
            actual_valid = actual[valid_mask]
            starts_valid = starts[valid_mask]
            metrics = forecast_event_metrics(actual_valid, pred_valid, starts_valid)
            metric_rows.append({"split": split, "method": method, **metrics})
            event_table = forecast_event_metric_table(actual_valid, pred_valid, starts_valid)
            event_table.insert(0, "method", method)
            event_table.insert(0, "split", split)
            event_frames.append(event_table)
            month_summary = summarize_event_metrics_by_start_month(event_table)
            if not month_summary.empty:
                month_summary.insert(0, "method", method)
                month_summary.insert(0, "split", split)
                month_frames.append(month_summary)
        prediction_frames.append(
            _prediction_event_rows(
                split,
                starts,
                actual,
                informer,
                analog,
                corrected_raw,
                corrected,
                seasonal_floors,
            )
        )

    metrics_df = pd.DataFrame(metric_rows)
    weight_search.to_csv(os.path.join(output_dir, "analog_blend_weight_search.csv"), index=False)
    metrics_df.to_csv(os.path.join(output_dir, "analog_correction_metrics.csv"), index=False)
    pd.concat(event_frames, ignore_index=True).to_csv(
        os.path.join(output_dir, "analog_correction_event_metrics.csv"),
        index=False,
    )
    if month_frames:
        pd.concat(month_frames, ignore_index=True).to_csv(
            os.path.join(output_dir, "analog_correction_start_month_metrics.csv"),
            index=False,
        )
    pd.concat(prediction_frames, ignore_index=True).to_csv(
        os.path.join(output_dir, "analog_correction_prediction_events.csv"),
        index=False,
    )
    if similar_frames:
        pd.concat(similar_frames, ignore_index=True).to_csv(
            os.path.join(output_dir, "analog_similar_periods.csv"),
            index=False,
        )

    report_path = os.path.join(output_dir, "analog_correction_report.md")
    with open(report_path, "w", encoding="utf-8") as f:
        f.write("# 相似起报时段后处理订正报告\n\n")
        f.write("## 方法\n\n")
        f.write(
            "本模块不改变 Informer 主模型。对每个起报时间，检索历史同月且未来 12 个月径流已经完全可知的相似起报时段，"
            "用相似时段后续实测径流构造类比预报，再在验证期搜索 Informer 与类比预报的线性融合权重。\n\n"
        )
        f.write(f"- Top K 相似时段：`{cfg.top_k}`\n")
        f.write(f"- 入库流量相似度权重：`{cfg.target_weight:.2f}`\n")
        f.write(f"- 最少相似候选数：`{cfg.min_candidates}`\n")
        f.write(f"- 季节性水文下限分位数：`{cfg.seasonal_floor_quantile:.2f}`\n")
        f.write(f"- 验证期最佳 Informer 权重：`{best_weight:.2f}`\n\n")
        f.write("## 总体指标\n\n")
        f.write(dataframe_to_markdown_table(metrics_df))
        f.write("\n\n")
        f.write("## 验证期权重搜索\n\n")
        f.write(dataframe_to_markdown_table(weight_search.head(12)))
        f.write("\n")
    return {
        "best_weight": best_weight,
        "metrics": metrics_df,
        "weight_search": weight_search,
    }


def parse_args() -> AnalogConfig:
    parser = argparse.ArgumentParser(description="Analog-period post-processing correction for Informer forecasts.")
    parser.add_argument("--top-k", type=int, default=5)
    parser.add_argument("--min-candidates", type=int, default=3)
    parser.add_argument("--weight-step", type=float, default=0.05)
    parser.add_argument("--checkpoint-path", type=str, default=AnalogConfig.checkpoint_path)
    parser.add_argument("--data-path", type=str, default=AnalogConfig.data_path)
    parser.add_argument("--output-dir", type=str, default=AnalogConfig.output_dir)
    parser.add_argument("--seasonal-floor-quantile", type=float, default=AnalogConfig.seasonal_floor_quantile)
    parser.add_argument("--min-floor-samples", type=int, default=AnalogConfig.min_floor_samples)
    args = parser.parse_args()
    return AnalogConfig(
        data_path=args.data_path,
        checkpoint_path=args.checkpoint_path,
        output_dir=args.output_dir,
        top_k=args.top_k,
        min_candidates=args.min_candidates,
        weight_step=args.weight_step,
        seasonal_floor_quantile=args.seasonal_floor_quantile,
        min_floor_samples=args.min_floor_samples,
    )


def main() -> None:
    cfg = parse_args()
    result = run_analog_correction(cfg)
    print(result["metrics"].to_string(index=False))


if __name__ == "__main__":
    main()
