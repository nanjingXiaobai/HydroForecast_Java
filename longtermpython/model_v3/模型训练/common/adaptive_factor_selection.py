"""
Forecast-oriented adaptive factor selection for monthly inflow forecasting.

This module is a parallel replacement for fixed Top-N factor screening. It keeps
the current project's monthly data assumptions, but chooses the final factor set
by validation forecasting skill instead of a hard-coded count.
"""

from __future__ import annotations

import argparse
import os
import time
from dataclasses import dataclass
from itertools import combinations
from typing import Iterable

import numpy as np
import pandas as pd
from sklearn.ensemble import RandomForestRegressor
from sklearn.experimental import enable_iterative_imputer  # noqa: F401
from sklearn.feature_selection import mutual_info_regression
from sklearn.impute import IterativeImputer


def log(message: str) -> None:
    print(f"[{time.strftime('%H:%M:%S')}] {message}")


def nse(actual: np.ndarray, predicted: np.ndarray) -> float:
    actual = np.asarray(actual, dtype=float)
    predicted = np.asarray(predicted, dtype=float)
    mask = np.isfinite(actual) & np.isfinite(predicted)
    actual = actual[mask]
    predicted = predicted[mask]
    if actual.size == 0:
        return float("nan")
    denominator = np.sum((actual - np.mean(actual)) ** 2)
    if denominator <= 0:
        return float("nan")
    return float(1.0 - np.sum((actual - predicted) ** 2) / denominator)


def rmse(actual: np.ndarray, predicted: np.ndarray) -> float:
    actual = np.asarray(actual, dtype=float)
    predicted = np.asarray(predicted, dtype=float)
    mask = np.isfinite(actual) & np.isfinite(predicted)
    if not np.any(mask):
        return float("nan")
    return float(np.sqrt(np.mean((actual[mask] - predicted[mask]) ** 2)))


def mae(actual: np.ndarray, predicted: np.ndarray) -> float:
    actual = np.asarray(actual, dtype=float)
    predicted = np.asarray(predicted, dtype=float)
    mask = np.isfinite(actual) & np.isfinite(predicted)
    if not np.any(mask):
        return float("nan")
    return float(np.mean(np.abs(actual[mask] - predicted[mask])))


def pbias(actual: np.ndarray, predicted: np.ndarray) -> float:
    actual = np.asarray(actual, dtype=float)
    predicted = np.asarray(predicted, dtype=float)
    mask = np.isfinite(actual) & np.isfinite(predicted)
    actual = actual[mask]
    predicted = predicted[mask]
    denominator = np.sum(actual)
    if actual.size == 0 or abs(denominator) <= 1e-12:
        return float("nan")
    return float(100.0 * np.sum(predicted - actual) / denominator)


def sequence_regression_metrics(actual: np.ndarray, predicted: np.ndarray) -> dict[str, float]:
    """Evaluate multi-step forecasts after flattening all forecast horizons."""
    actual_flat = np.asarray(actual, dtype=float).reshape(-1)
    predicted_flat = np.asarray(predicted, dtype=float).reshape(-1)
    return {
        "nse": nse(actual_flat, predicted_flat),
        "rmse": rmse(actual_flat, predicted_flat),
        "mae": mae(actual_flat, predicted_flat),
        "r": safe_corr(actual_flat, predicted_flat),
        "pbias": pbias(actual_flat, predicted_flat),
    }


def _finite_mean(values: list[float]) -> float:
    arr = np.asarray(values, dtype=float)
    arr = arr[np.isfinite(arr)]
    if arr.size == 0:
        return float("nan")
    return float(np.mean(arr))


def _finite_std(values: list[float]) -> float:
    arr = np.asarray(values, dtype=float)
    arr = arr[np.isfinite(arr)]
    if arr.size == 0:
        return float("nan")
    return float(np.std(arr, ddof=0))


def _finite_worst(values: list[float], higher_is_better: bool) -> float:
    arr = np.asarray(values, dtype=float)
    arr = arr[np.isfinite(arr)]
    if arr.size == 0:
        return float("nan")
    return float(np.min(arr) if higher_is_better else np.max(arr))


def forecast_event_metric_table(
    actual: np.ndarray,
    predicted: np.ndarray,
    forecast_starts: Iterable[pd.Timestamp] | None = None,
) -> pd.DataFrame:
    actual = np.asarray(actual, dtype=float)
    predicted = np.asarray(predicted, dtype=float)
    if actual.shape != predicted.shape:
        raise ValueError("actual and predicted must have the same shape")
    if actual.ndim != 2:
        raise ValueError("actual and predicted must be 2D: forecast_events x horizon")

    if forecast_starts is None:
        starts = [pd.NaT] * actual.shape[0]
    else:
        starts = list(forecast_starts)
        if len(starts) != actual.shape[0]:
            raise ValueError("forecast_starts length must match forecast event count")

    rows: list[dict[str, float | int | str]] = []
    for i, (actual_row, predicted_row, start) in enumerate(zip(actual, predicted, starts), start=1):
        start_ts = pd.Timestamp(start) if not pd.isna(start) else pd.NaT
        rows.append(
            {
                "event_index": i,
                "forecast_start": "" if pd.isna(start_ts) else start_ts.strftime("%Y-%m"),
                "start_month": np.nan if pd.isna(start_ts) else int(start_ts.month),
                "nse": nse(actual_row, predicted_row),
                "rmse": rmse(actual_row, predicted_row),
                "mae": mae(actual_row, predicted_row),
                "r": safe_corr(actual_row, predicted_row),
                "pbias": pbias(actual_row, predicted_row),
            }
        )
    return pd.DataFrame(rows)


def summarize_forecast_event_metrics(event_metrics: pd.DataFrame) -> dict[str, float]:
    if event_metrics.empty:
        return {
            "nse": float("nan"),
            "rmse": float("nan"),
            "mae": float("nan"),
            "r": float("nan"),
            "pbias": float("nan"),
            "nse_std": float("nan"),
            "rmse_std": float("nan"),
            "mae_std": float("nan"),
            "r_std": float("nan"),
            "pbias_std": float("nan"),
            "nse_worst": float("nan"),
            "rmse_worst": float("nan"),
            "mae_worst": float("nan"),
            "r_worst": float("nan"),
            "abs_pbias_worst": float("nan"),
            "event_count": 0,
        }
    return {
        "nse": _finite_mean(event_metrics["nse"].tolist()),
        "rmse": _finite_mean(event_metrics["rmse"].tolist()),
        "mae": _finite_mean(event_metrics["mae"].tolist()),
        "r": _finite_mean(event_metrics["r"].tolist()),
        "pbias": _finite_mean(event_metrics["pbias"].tolist()),
        "nse_std": _finite_std(event_metrics["nse"].tolist()),
        "rmse_std": _finite_std(event_metrics["rmse"].tolist()),
        "mae_std": _finite_std(event_metrics["mae"].tolist()),
        "r_std": _finite_std(event_metrics["r"].tolist()),
        "pbias_std": _finite_std(event_metrics["pbias"].tolist()),
        "nse_worst": _finite_worst(event_metrics["nse"].tolist(), higher_is_better=True),
        "rmse_worst": _finite_worst(event_metrics["rmse"].tolist(), higher_is_better=False),
        "mae_worst": _finite_worst(event_metrics["mae"].tolist(), higher_is_better=False),
        "r_worst": _finite_worst(event_metrics["r"].tolist(), higher_is_better=True),
        "abs_pbias_worst": _finite_worst(event_metrics["pbias"].abs().tolist(), higher_is_better=False),
        "event_count": int(len(event_metrics)),
    }


def forecast_event_metrics(
    actual: np.ndarray,
    predicted: np.ndarray,
    forecast_starts: Iterable[pd.Timestamp] | None = None,
) -> dict[str, float]:
    actual = np.asarray(actual, dtype=float)
    predicted = np.asarray(predicted, dtype=float)
    if actual.shape != predicted.shape:
        raise ValueError("actual and predicted must have the same shape")
    if actual.ndim != 2:
        raise ValueError("actual and predicted must be 2D: forecast_events x horizon")

    finite = np.isfinite(actual) & np.isfinite(predicted)
    actual_masked = np.where(finite, actual, np.nan)
    predicted_masked = np.where(finite, predicted, np.nan)
    event_count = actual.shape[0]

    actual_mean = np.nanmean(actual_masked, axis=1)
    sse = np.nansum((actual_masked - predicted_masked) ** 2, axis=1)
    denom = np.nansum((actual_masked - actual_mean[:, None]) ** 2, axis=1)
    nse_values = np.where(denom > 0, 1.0 - sse / denom, np.nan)
    rmse_values = np.sqrt(np.nanmean((actual_masked - predicted_masked) ** 2, axis=1))
    mae_values = np.nanmean(np.abs(actual_masked - predicted_masked), axis=1)
    actual_sum = np.nansum(actual_masked, axis=1)
    pbias_values = np.where(
        np.abs(actual_sum) > 1e-12,
        100.0 * np.nansum(predicted_masked - actual_masked, axis=1) / actual_sum,
        np.nan,
    )

    actual_centered = actual_masked - actual_mean[:, None]
    predicted_mean = np.nanmean(predicted_masked, axis=1)
    predicted_centered = predicted_masked - predicted_mean[:, None]
    corr_num = np.nansum(actual_centered * predicted_centered, axis=1)
    corr_den = np.sqrt(
        np.nansum(actual_centered**2, axis=1)
        * np.nansum(predicted_centered**2, axis=1)
    )
    r_values = np.where(corr_den > 0, corr_num / corr_den, np.nan)

    return {
        "nse": _finite_mean(nse_values.tolist()),
        "rmse": _finite_mean(rmse_values.tolist()),
        "mae": _finite_mean(mae_values.tolist()),
        "r": _finite_mean(r_values.tolist()),
        "pbias": _finite_mean(pbias_values.tolist()),
        "nse_std": _finite_std(nse_values.tolist()),
        "rmse_std": _finite_std(rmse_values.tolist()),
        "mae_std": _finite_std(mae_values.tolist()),
        "r_std": _finite_std(r_values.tolist()),
        "pbias_std": _finite_std(pbias_values.tolist()),
        "nse_worst": _finite_worst(nse_values.tolist(), higher_is_better=True),
        "rmse_worst": _finite_worst(rmse_values.tolist(), higher_is_better=False),
        "mae_worst": _finite_worst(mae_values.tolist(), higher_is_better=False),
        "r_worst": _finite_worst(r_values.tolist(), higher_is_better=True),
        "abs_pbias_worst": _finite_worst(np.abs(pbias_values).tolist(), higher_is_better=False),
        "event_count": int(event_count),
    }


def summarize_event_metrics_by_start_month(event_metrics: pd.DataFrame) -> pd.DataFrame:
    if event_metrics.empty or "start_month" not in event_metrics.columns:
        return pd.DataFrame()
    rows: list[dict[str, float | int]] = []
    for month, group in event_metrics.dropna(subset=["start_month"]).groupby("start_month"):
        summary = summarize_forecast_event_metrics(group)
        rows.append({"start_month": int(month), **summary})
    return pd.DataFrame(rows).sort_values(
        ["nse", "rmse", "mae", "abs_pbias_worst"],
        ascending=[False, True, True, True],
    ).reset_index(drop=True)


def safe_corr(a: np.ndarray, b: np.ndarray, method: str = "pearson") -> float:
    frame = pd.DataFrame({"a": a, "b": b}).replace([np.inf, -np.inf], np.nan).dropna()
    if len(frame) < 3:
        return 0.0
    if frame["a"].nunique() <= 1 or frame["b"].nunique() <= 1:
        return 0.0
    value = frame["a"].corr(frame["b"], method=method)
    if pd.isna(value):
        return 0.0
    return float(value)


def _max_consecutive_true(values: Iterable[bool]) -> int:
    best = 0
    current = 0
    for value in values:
        if value:
            current += 1
            best = max(best, current)
        else:
            current = 0
    return best


def filter_by_missing_quality(
    climate_df: pd.DataFrame,
    train_end_index: int,
    missing_threshold: float,
    max_consecutive_missing: int,
) -> list[str]:
    train_climate = climate_df.iloc[:train_end_index]
    kept: list[str] = []
    for col in train_climate.columns:
        missing_mask = train_climate[col].isna()
        missing_rate = float(missing_mask.mean())
        longest_gap = _max_consecutive_true(missing_mask.tolist())
        if missing_rate <= missing_threshold and longest_gap <= max_consecutive_missing:
            kept.append(col)
    return kept


def metrics_pass_constraints(
    current: dict[str, float],
    candidate: dict[str, float],
    min_nse_improvement: float,
    max_rmse_worsen_ratio: float,
    max_mae_worsen_ratio: float,
    max_r_drop: float,
    max_abs_pbias_worsen: float,
) -> bool:
    if not np.isfinite(candidate.get("nse", np.nan)):
        return False
    if candidate["nse"] - current["nse"] < min_nse_improvement:
        return False
    if np.isfinite(current.get("rmse", np.nan)) and np.isfinite(candidate.get("rmse", np.nan)):
        if candidate["rmse"] > current["rmse"] * (1.0 + max_rmse_worsen_ratio):
            return False
    if np.isfinite(current.get("mae", np.nan)) and np.isfinite(candidate.get("mae", np.nan)):
        if candidate["mae"] > current["mae"] * (1.0 + max_mae_worsen_ratio):
            return False
    if np.isfinite(current.get("r", np.nan)) and np.isfinite(candidate.get("r", np.nan)):
        if candidate["r"] < current["r"] - max_r_drop:
            return False
    if np.isfinite(current.get("pbias", np.nan)) and np.isfinite(candidate.get("pbias", np.nan)):
        if abs(candidate["pbias"]) > abs(current["pbias"]) + max_abs_pbias_worsen:
            return False
    return True


@dataclass(frozen=True)
class RollingWindow:
    train_end: pd.Timestamp
    val_start: pd.Timestamp
    val_end: pd.Timestamp


def make_default_rolling_windows(index: pd.DatetimeIndex) -> list[RollingWindow]:
    raw_windows = [
        ("1995-12-01", "1996-01-01", "2001-01-01"),
        ("2000-12-01", "2001-01-01", "2006-01-01"),
        ("2005-12-01", "2006-01-01", "2011-01-01"),
        ("2010-12-01", "2011-01-01", "2016-01-01"),
    ]
    min_time = index.min()
    max_time = index.max()
    windows: list[RollingWindow] = []
    for train_end, val_start, val_end in raw_windows:
        train_end_ts = pd.Timestamp(train_end)
        val_start_ts = pd.Timestamp(val_start)
        val_end_ts = pd.Timestamp(val_end)
        if min_time <= train_end_ts and val_end_ts <= max_time + pd.offsets.MonthBegin(1):
            windows.append(
                RollingWindow(
                    train_end=train_end_ts,
                    val_start=val_start_ts,
                    val_end=val_end_ts,
                )
            )
    if windows:
        return windows

    # 不同电站的有效历史起点可能不同。固定历史窗口不可用时，
    # 根据当前数据范围生成两个 expanding-train 滚动验证窗口。
    n = len(index)
    validation_months = max(12, min(60, n // 5))
    if n < validation_months * 3 + 12:
        return []
    for train_start in (n - validation_months * 2, n - validation_months):
        val_start_ts = pd.Timestamp(index[train_start])
        val_end_pos = train_start + validation_months
        if val_end_pos >= n:
            val_end_ts = pd.Timestamp(index[-1]) + pd.offsets.MonthBegin(1)
        else:
            val_end_ts = pd.Timestamp(index[val_end_pos])
        windows.append(
            RollingWindow(
                train_end=pd.Timestamp(index[train_start - 1]),
                val_start=val_start_ts,
                val_end=val_end_ts,
            )
        )
    return windows


def summarize_rolling_metrics(metrics: pd.DataFrame) -> dict[str, float]:
    if metrics.empty:
        return {
            "mean_nse": float("nan"),
            "min_nse": float("nan"),
            "std_nse": float("nan"),
            "mean_rmse": float("nan"),
            "mean_mae": float("nan"),
            "mean_r": float("nan"),
            "mean_pbias": float("nan"),
            "mean_abs_pbias": float("nan"),
        }
    return {
        "mean_nse": float(metrics["nse"].mean()),
        "min_nse": float(metrics["nse"].min()),
        "std_nse": float(metrics["nse"].std(ddof=0)),
        "mean_rmse": float(metrics["rmse"].mean()),
        "mean_mae": float(metrics["mae"].mean()),
        "mean_r": float(metrics["r"].mean()),
        "mean_pbias": float(metrics["pbias"].mean()),
        "mean_abs_pbias": float(metrics["pbias"].abs().mean()),
    }


def rolling_metrics_pass_constraints(
    current: dict[str, float],
    candidate: dict[str, float],
    min_nse_improvement: float,
    max_rmse_worsen_ratio: float,
    max_mae_worsen_ratio: float,
    max_r_drop: float,
    max_abs_pbias_worsen: float,
    max_min_nse_drop: float,
) -> bool:
    if not np.isfinite(candidate.get("mean_nse", np.nan)):
        return False
    if candidate["mean_nse"] - current["mean_nse"] < min_nse_improvement:
        return False
    if candidate["mean_rmse"] > current["mean_rmse"] * (1.0 + max_rmse_worsen_ratio):
        return False
    if candidate["mean_mae"] > current["mean_mae"] * (1.0 + max_mae_worsen_ratio):
        return False
    if candidate["mean_r"] < current["mean_r"] - max_r_drop:
        return False
    if candidate["mean_abs_pbias"] > current["mean_abs_pbias"] + max_abs_pbias_worsen:
        return False
    if candidate["min_nse"] < current["min_nse"] - max_min_nse_drop:
        return False
    return True


def _lagged_pair(
    target: pd.Series,
    factor: pd.Series,
    lag: int,
    train_end_index: int,
) -> pd.DataFrame:
    target_train = target.iloc[:train_end_index]
    factor_train = factor.iloc[:train_end_index]
    pair = pd.concat([target_train, factor_train.shift(lag)], axis=1).dropna()
    pair.columns = ["target", "factor"]
    return pair


def score_candidate_factors(
    target: pd.Series,
    climate_df: pd.DataFrame,
    max_lag: int,
    train_end_index: int,
    random_state: int = 42,
) -> pd.DataFrame:
    rows: list[dict[str, float | int | str]] = []
    for col in climate_df.columns:
        best_mi = -np.inf
        best_lag = 1
        best_pearson = 0.0
        best_spearman = 0.0

        for lag in range(1, max_lag + 1):
            pair = _lagged_pair(target, climate_df[col], lag, train_end_index)
            if len(pair) < 10 or pair["factor"].nunique() <= 1:
                continue

            x = pair["factor"].to_numpy(dtype=float).reshape(-1, 1)
            y = pair["target"].to_numpy(dtype=float)
            mi = float(mutual_info_regression(x, y, random_state=random_state)[0])
            pearson = abs(safe_corr(pair["target"], pair["factor"], method="pearson"))
            spearman = abs(safe_corr(pair["target"], pair["factor"], method="spearman"))

            if mi > best_mi:
                best_mi = mi
                best_lag = lag
            best_pearson = max(best_pearson, pearson)
            best_spearman = max(best_spearman, spearman)

        if not np.isfinite(best_mi):
            best_mi = 0.0

        rows.append(
            {
                "code": col,
                "mi_score": best_mi,
                "best_lag": best_lag,
                "pearson_abs": best_pearson,
                "spearman_abs": best_spearman,
                "combined_score": best_mi + best_pearson + best_spearman,
            }
        )

    return pd.DataFrame(rows).sort_values("combined_score", ascending=False).reset_index(
        drop=True
    )


def remove_redundant_factors(
    scores: pd.DataFrame,
    climate_df: pd.DataFrame,
    train_end_index: int,
    corr_threshold: float = 0.9,
) -> list[str]:
    kept: list[str] = []
    train_climate = climate_df.iloc[:train_end_index]
    for code in scores["code"].tolist():
        redundant = False
        for existing in kept:
            corr = abs(safe_corr(train_climate[code], train_climate[existing]))
            if corr >= corr_threshold:
                redundant = True
                break
        if not redundant:
            kept.append(code)
    return kept


def build_supervised_forecast_matrix(
    df: pd.DataFrame,
    feature_cols: list[str],
    target_col: str,
    history_window: int,
    forecast_horizon: int,
    start_index: int = 0,
    end_index: int | None = None,
) -> tuple[np.ndarray, np.ndarray, pd.DatetimeIndex]:
    if end_index is None:
        end_index = len(df)
    if start_index < 0 or end_index > len(df):
        raise ValueError("start_index/end_index out of dataframe bounds")

    x_rows: list[np.ndarray] = []
    y_rows: list[float] = []
    forecast_starts: list[pd.Timestamp] = []

    last_start = end_index - history_window - forecast_horizon
    for i in range(start_index, last_start + 1):
        hist_start = i
        hist_end = i + history_window
        pred_end = hist_end + forecast_horizon
        x_window = df.iloc[hist_start:hist_end][feature_cols].to_numpy(dtype=float)
        y_window = df.iloc[hist_end:pred_end][target_col].to_numpy(dtype=float)
        if np.isnan(x_window).any() or np.isnan(y_window).any():
            continue
        x_rows.append(x_window.reshape(-1))
        y_rows.append(float(np.mean(y_window)))
        forecast_starts.append(df.index[hist_end])

    if not x_rows:
        return np.empty((0, len(feature_cols) * history_window)), np.empty(0), pd.DatetimeIndex([])
    return np.vstack(x_rows), np.asarray(y_rows), pd.DatetimeIndex(forecast_starts)


def build_supervised_forecast_matrix_multi_output(
    df: pd.DataFrame,
    feature_cols: list[str],
    target_col: str,
    history_window: int,
    forecast_horizon: int,
    start_index: int = 0,
    end_index: int | None = None,
) -> tuple[np.ndarray, np.ndarray, pd.DatetimeIndex]:
    if end_index is None:
        end_index = len(df)
    if start_index < 0 or end_index > len(df):
        raise ValueError("start_index/end_index out of dataframe bounds")

    x_rows: list[np.ndarray] = []
    y_rows: list[np.ndarray] = []
    forecast_starts: list[pd.Timestamp] = []

    last_start = end_index - history_window - forecast_horizon
    for i in range(start_index, last_start + 1):
        hist_start = i
        hist_end = i + history_window
        pred_end = hist_end + forecast_horizon
        x_window = df.iloc[hist_start:hist_end][feature_cols].to_numpy(dtype=float)
        y_window = df.iloc[hist_end:pred_end][target_col].to_numpy(dtype=float)
        if np.isnan(x_window).any() or np.isnan(y_window).any():
            continue
        x_rows.append(x_window.reshape(-1))
        y_rows.append(y_window)
        forecast_starts.append(df.index[hist_end])

    if not x_rows:
        return (
            np.empty((0, len(feature_cols) * history_window)),
            np.empty((0, forecast_horizon)),
            pd.DatetimeIndex([]),
        )
    return np.vstack(x_rows), np.vstack(y_rows), pd.DatetimeIndex(forecast_starts)


def _split_supervised_by_time(
    times: pd.DatetimeIndex,
    train_start_time: pd.Timestamp,
    val_start_time: pd.Timestamp,
    val_end_time: pd.Timestamp,
) -> tuple[np.ndarray, np.ndarray]:
    train_mask = times < val_start_time
    val_mask = (times >= val_start_time) & (times < val_end_time)
    if train_start_time is not None:
        train_mask = train_mask & (times >= train_start_time)
    return np.asarray(train_mask), np.asarray(val_mask)


def evaluate_feature_set(
    df: pd.DataFrame,
    feature_cols: list[str],
    target_col: str,
    history_window: int,
    forecast_horizon: int,
    val_start_time: pd.Timestamp,
    val_end_time: pd.Timestamp,
    random_state: int = 42,
    n_estimators: int = 80,
) -> dict[str, float]:
    x, y, times = build_supervised_forecast_matrix(
        df,
        feature_cols=feature_cols,
        target_col=target_col,
        history_window=history_window,
        forecast_horizon=forecast_horizon,
    )
    train_mask, val_mask = _split_supervised_by_time(
        times,
        train_start_time=times.min() if len(times) else None,
        val_start_time=val_start_time,
        val_end_time=val_end_time,
    )
    if train_mask.sum() < 20 or val_mask.sum() < 5:
        return {
            "nse": float("nan"),
            "rmse": float("nan"),
            "mae": float("nan"),
            "r": float("nan"),
            "pbias": float("nan"),
        }

    model = RandomForestRegressor(
        n_estimators=n_estimators,
        random_state=random_state,
        min_samples_leaf=3,
        n_jobs=-1,
    )
    model.fit(x[train_mask], y[train_mask])
    pred = model.predict(x[val_mask])
    actual = y[val_mask]
    return {
        "nse": nse(actual, pred),
        "rmse": rmse(actual, pred),
        "mae": mae(actual, pred),
        "r": safe_corr(actual, pred),
        "pbias": pbias(actual, pred),
    }


def evaluate_feature_set_multi_output(
    df: pd.DataFrame,
    feature_cols: list[str],
    target_col: str,
    history_window: int,
    forecast_horizon: int,
    val_start_time: pd.Timestamp,
    val_end_time: pd.Timestamp,
    random_state: int = 42,
    n_estimators: int = 80,
) -> dict[str, float]:
    x, y, times = build_supervised_forecast_matrix_multi_output(
        df,
        feature_cols=feature_cols,
        target_col=target_col,
        history_window=history_window,
        forecast_horizon=forecast_horizon,
    )
    train_mask, val_mask = _split_supervised_by_time(
        times,
        train_start_time=times.min() if len(times) else None,
        val_start_time=val_start_time,
        val_end_time=val_end_time,
    )
    if train_mask.sum() < 20 or val_mask.sum() < 5:
        return {
            "nse": float("nan"),
            "rmse": float("nan"),
            "mae": float("nan"),
            "r": float("nan"),
            "pbias": float("nan"),
        }

    model = RandomForestRegressor(
        n_estimators=n_estimators,
        random_state=random_state,
        min_samples_leaf=3,
        n_jobs=-1,
    )
    model.fit(x[train_mask], y[train_mask])
    pred = model.predict(x[val_mask])
    actual = y[val_mask]
    return forecast_event_metrics(actual, pred, times[val_mask])


def forward_select_features(
    df: pd.DataFrame,
    candidate_factors: list[str],
    target_col: str,
    history_window: int,
    forecast_horizon: int,
    val_start_time: pd.Timestamp,
    val_end_time: pd.Timestamp,
    max_selected_features: int,
    min_improvement: float,
    max_rmse_worsen_ratio: float = 0.02,
    max_mae_worsen_ratio: float = 0.02,
    max_r_drop: float = 0.02,
    max_abs_pbias_worsen: float = 5.0,
    random_state: int = 42,
    n_estimators: int = 80,
) -> pd.DataFrame:
    selected: list[str] = []
    remaining = list(candidate_factors)
    history: list[dict[str, object]] = []

    baseline_metrics = evaluate_feature_set(
        df,
        feature_cols=[target_col],
        target_col=target_col,
        history_window=history_window,
        forecast_horizon=forecast_horizon,
        val_start_time=val_start_time,
        val_end_time=val_end_time,
        random_state=random_state,
        n_estimators=n_estimators,
    )
    best_nse = baseline_metrics["nse"]
    history.append(
        {
            "step": 0,
            "added_factor": "",
            "features": target_col,
            "n_features": 0,
            **baseline_metrics,
            "improvement": 0.0,
        }
    )

    for step in range(1, max_selected_features + 1):
        round_results: list[dict[str, object]] = []
        for factor in remaining:
            trial_features = [target_col] + selected + [factor]
            metrics = evaluate_feature_set(
                df,
                feature_cols=trial_features,
                target_col=target_col,
                history_window=history_window,
                forecast_horizon=forecast_horizon,
                val_start_time=val_start_time,
                val_end_time=val_end_time,
                random_state=random_state,
                n_estimators=n_estimators,
            )
            round_results.append({"factor": factor, **metrics})

        current_metrics = {
            "nse": float(best_nse),
            "rmse": float(history[-1]["rmse"]),
            "mae": float(history[-1]["mae"]),
            "r": float(history[-1]["r"]),
            "pbias": float(history[-1]["pbias"]),
        }
        valid_results = [
            r
            for r in round_results
            if metrics_pass_constraints(
                current_metrics,
                r,
                min_nse_improvement=min_improvement,
                max_rmse_worsen_ratio=max_rmse_worsen_ratio,
                max_mae_worsen_ratio=max_mae_worsen_ratio,
                max_r_drop=max_r_drop,
                max_abs_pbias_worsen=max_abs_pbias_worsen,
            )
        ]
        if not valid_results:
            break
        best_round = sorted(
            valid_results,
            key=lambda r: (
                -float(r["nse"]),
                float(r["rmse"]),
                float(r["mae"]),
                abs(float(r["pbias"])),
                -float(r["r"]),
            ),
        )[0]
        improvement = float(best_round["nse"] - best_nse)

        added = str(best_round["factor"])
        selected.append(added)
        remaining.remove(added)
        best_nse = float(best_round["nse"])
        history.append(
            {
                "step": step,
                "added_factor": added,
                "features": ",".join([target_col] + selected),
                "n_features": len(selected),
                "nse": best_round["nse"],
                "rmse": best_round["rmse"],
                "mae": best_round["mae"],
                "r": best_round["r"],
                "pbias": best_round["pbias"],
                "improvement": improvement,
            }
        )

    return pd.DataFrame(history)


def evaluate_feature_set_rolling(
    df: pd.DataFrame,
    feature_cols: list[str],
    target_col: str,
    history_window: int,
    forecast_horizon: int,
    windows: list[RollingWindow],
    random_state: int = 42,
    n_estimators: int = 80,
) -> tuple[dict[str, float], pd.DataFrame]:
    rows: list[dict[str, float | str]] = []
    for i, window in enumerate(windows, start=1):
        metrics = evaluate_feature_set_multi_output(
            df,
            feature_cols=feature_cols,
            target_col=target_col,
            history_window=history_window,
            forecast_horizon=forecast_horizon,
            val_start_time=window.val_start,
            val_end_time=window.val_end,
            random_state=random_state,
            n_estimators=n_estimators,
        )
        rows.append(
            {
                "window": i,
                "train_end": window.train_end.strftime("%Y-%m"),
                "val_start": window.val_start.strftime("%Y-%m"),
                "val_end": (window.val_end - pd.offsets.MonthBegin(1)).strftime("%Y-%m"),
                **metrics,
            }
        )
    metrics_df = pd.DataFrame(rows)
    return summarize_rolling_metrics(metrics_df), metrics_df


def forward_select_features_rolling(
    df: pd.DataFrame,
    candidate_factors: list[str],
    target_col: str,
    history_window: int,
    forecast_horizon: int,
    windows: list[RollingWindow],
    max_selected_features: int,
    min_improvement: float,
    max_rmse_worsen_ratio: float = 0.02,
    max_mae_worsen_ratio: float = 0.02,
    max_r_drop: float = 0.02,
    max_abs_pbias_worsen: float = 5.0,
    max_min_nse_drop: float = 0.02,
    random_state: int = 42,
    n_estimators: int = 80,
) -> tuple[pd.DataFrame, pd.DataFrame]:
    selected: list[str] = []
    remaining = list(candidate_factors)
    history: list[dict[str, object]] = []
    window_rows: list[pd.DataFrame] = []

    baseline_summary, baseline_windows = evaluate_feature_set_rolling(
        df,
        feature_cols=[target_col],
        target_col=target_col,
        history_window=history_window,
        forecast_horizon=forecast_horizon,
        windows=windows,
        random_state=random_state,
        n_estimators=n_estimators,
    )
    best_summary = baseline_summary
    history.append(
        {
            "step": 0,
            "added_factor": "",
            "features": target_col,
            "n_features": 0,
            **baseline_summary,
            "improvement": 0.0,
        }
    )
    baseline_windows.insert(0, "features", target_col)
    baseline_windows.insert(0, "step", 0)
    window_rows.append(baseline_windows)

    for step in range(1, max_selected_features + 1):
        round_results: list[dict[str, object]] = []
        round_windows: dict[str, pd.DataFrame] = {}
        for factor in remaining:
            trial_features = [target_col] + selected + [factor]
            summary, metrics_df = evaluate_feature_set_rolling(
                df,
                feature_cols=trial_features,
                target_col=target_col,
                history_window=history_window,
                forecast_horizon=forecast_horizon,
                windows=windows,
                random_state=random_state,
                n_estimators=n_estimators,
            )
            round_results.append({"factor": factor, **summary})
            round_windows[factor] = metrics_df

        valid_results = [
            r
            for r in round_results
            if rolling_metrics_pass_constraints(
                best_summary,
                r,
                min_nse_improvement=min_improvement,
                max_rmse_worsen_ratio=max_rmse_worsen_ratio,
                max_mae_worsen_ratio=max_mae_worsen_ratio,
                max_r_drop=max_r_drop,
                max_abs_pbias_worsen=max_abs_pbias_worsen,
                max_min_nse_drop=max_min_nse_drop,
            )
        ]
        if not valid_results:
            break

        best_round = sorted(
            valid_results,
            key=lambda r: (
                -float(r["mean_nse"]),
                -float(r["min_nse"]),
                float(r["std_nse"]),
                float(r["mean_rmse"]),
                float(r["mean_mae"]),
                float(r["mean_abs_pbias"]),
                -float(r["mean_r"]),
            ),
        )[0]
        improvement = float(best_round["mean_nse"] - best_summary["mean_nse"])
        added = str(best_round["factor"])
        selected.append(added)
        remaining.remove(added)
        best_summary = {k: float(best_round[k]) for k in best_summary.keys()}
        features = ",".join([target_col] + selected)
        history.append(
            {
                "step": step,
                "added_factor": added,
                "features": features,
                "n_features": len(selected),
                **best_summary,
                "improvement": improvement,
            }
        )
        selected_windows = round_windows[added].copy()
        selected_windows.insert(0, "features", features)
        selected_windows.insert(0, "step", step)
        window_rows.append(selected_windows)

    return pd.DataFrame(history), pd.concat(window_rows, ignore_index=True)


def _combo_sort_values(row: dict[str, object] | pd.Series) -> tuple[float, float, float, float, float, float, float, int]:
    return (
        -float(row["mean_nse"]),
        -float(row["min_nse"]),
        float(row["std_nse"]),
        float(row["mean_rmse"]),
        float(row["mean_mae"]),
        float(row["mean_abs_pbias"]),
        -float(row["mean_r"]),
        int(row["n_features"]),
    )


def sort_combination_results(results: pd.DataFrame) -> pd.DataFrame:
    if results.empty:
        return results
    sort_cols = [
        "mean_nse",
        "min_nse",
        "std_nse",
        "mean_rmse",
        "mean_mae",
        "mean_abs_pbias",
        "mean_r",
        "n_features",
    ]
    ascending = [False, False, True, True, True, True, False, True]
    return results.sort_values(sort_cols, ascending=ascending).reset_index(drop=True)


def expand_beam_combinations(
    candidate_factors: list[str],
    previous_combos: list[tuple[str, ...]],
    target_size: int,
) -> list[tuple[str, ...]]:
    seen: set[tuple[str, ...]] = set()
    expanded: list[tuple[str, ...]] = []
    for combo in previous_combos:
        combo_set = set(combo)
        for factor in candidate_factors:
            if factor in combo_set:
                continue
            new_combo = tuple(sorted((*combo, factor), key=candidate_factors.index))
            if len(new_combo) != target_size or new_combo in seen:
                continue
            seen.add(new_combo)
            expanded.append(new_combo)
    return expanded


def search_factor_combinations_rolling(
    df: pd.DataFrame,
    candidate_factors: list[str],
    target_col: str,
    history_window: int,
    forecast_horizon: int,
    windows: list[RollingWindow],
    max_combo_size: int,
    beam_width: int,
    top_k: int,
    random_state: int = 42,
    n_estimators: int = 80,
) -> tuple[pd.DataFrame, pd.DataFrame]:
    all_rows: list[dict[str, object]] = []
    window_rows: list[pd.DataFrame] = []
    previous_level_combos: list[tuple[str, ...]] = []

    for size in range(1, max_combo_size + 1):
        if size == 1:
            combos_to_eval = [(factor,) for factor in candidate_factors]
        else:
            combos_to_eval = expand_beam_combinations(
                candidate_factors,
                previous_level_combos,
                target_size=size,
            )
        if not combos_to_eval:
            break

        level_rows: list[dict[str, object]] = []
        for combo_index, combo in enumerate(combos_to_eval, start=1):
            features = [target_col] + list(combo)
            summary, metrics_df = evaluate_feature_set_rolling(
                df,
                feature_cols=features,
                target_col=target_col,
                history_window=history_window,
                forecast_horizon=forecast_horizon,
                windows=windows,
                random_state=random_state,
                n_estimators=n_estimators,
            )
            combo_name = ",".join(combo)
            row = {
                "combo_size": size,
                "combo_index": combo_index,
                "factors": combo_name,
                "features": ",".join(features),
                "n_features": size,
                **summary,
            }
            level_rows.append(row)
            metrics_for_combo = metrics_df.copy()
            metrics_for_combo.insert(0, "factors", combo_name)
            metrics_for_combo.insert(0, "combo_size", size)
            window_rows.append(metrics_for_combo)

        level_df = sort_combination_results(pd.DataFrame(level_rows))
        all_rows.extend(level_df.to_dict("records"))
        previous_level_combos = [
            tuple(str(row["factors"]).split(","))
            for _, row in level_df.head(beam_width).iterrows()
        ]

    all_df = sort_combination_results(pd.DataFrame(all_rows))
    if top_k > 0:
        all_df = all_df.head(top_k).reset_index(drop=True)
    windows_df = pd.concat(window_rows, ignore_index=True) if window_rows else pd.DataFrame()
    return all_df, windows_df


def choose_smallest_near_best(
    history: pd.DataFrame,
    metric: str = "nse",
    tolerance: float = 0.01,
) -> pd.Series:
    if history.empty:
        raise ValueError("history is empty")
    best_value = history[metric].max()
    eligible = history[history[metric] >= best_value - tolerance].copy()
    if "mean_abs_pbias" in eligible.columns:
        sort_cols = ["n_features", metric, "mean_abs_pbias", "mean_rmse", "mean_mae", "mean_r"]
        ascending = [True, False, True, True, True, False]
    elif "pbias" in eligible.columns:
        eligible["abs_pbias"] = eligible["pbias"].abs()
        sort_cols = ["n_features", metric, "abs_pbias", "rmse", "mae", "r"]
        ascending = [True, False, True, True, True, False]
    else:
        sort_cols = ["n_features", metric]
        ascending = [True, False]
    eligible = eligible.sort_values(sort_cols, ascending=ascending)
    return eligible.iloc[0]


def dataframe_to_markdown_table(frame: pd.DataFrame) -> str:
    """Render a small dataframe as a Markdown table without optional deps."""
    columns = [str(c) for c in frame.columns]
    lines = [
        "| " + " | ".join(columns) + " |",
        "| " + " | ".join(["---"] * len(columns)) + " |",
    ]
    for _, row in frame.iterrows():
        values = []
        for value in row.tolist():
            if isinstance(value, float):
                values.append(f"{value:.6g}")
            else:
                values.append(str(value))
        lines.append("| " + " | ".join(values) + " |")
    return "\n".join(lines)


@dataclass
class SelectionConfig:
    runoff_path: str = "inflow_murong.csv"
    oce_path: str = "M_Oce_Er.csv"
    atm_path: str = "M_Atm_Nc.csv"
    ext_path: str = "M_Ext.csv"
    output_dir: str = "factor_murong"
    target_col: str = "inflow"
    missing_threshold: float = 0.05
    max_consecutive_missing: int = 6
    max_lag: int = 12
    train_ratio: float = 0.7
    val_ratio: float = 0.15
    initial_candidate_count: int = 40
    redundancy_corr_threshold: float = 0.9
    max_selected_features: int = 15
    min_improvement: float = 0.005
    max_rmse_worsen_ratio: float = 0.02
    max_mae_worsen_ratio: float = 0.02
    max_r_drop: float = 0.02
    max_abs_pbias_worsen: float = 5.0
    max_min_nse_drop: float = 0.02
    near_best_tolerance: float = 0.01
    history_window: int = 12
    forecast_horizon: int = 12
    combo_max_size: int = 4
    combo_beam_width: int = 8
    combo_top_k: int = 12
    combo_n_estimators: int = 40
    random_state: int = 42
    n_estimators: int = 80


def _read_time_csv(path: str) -> pd.DataFrame:
    df = pd.read_csv(path)
    time_col = "TIME" if "TIME" in df.columns else "time"
    if time_col not in df.columns:
        raise ValueError(f"{path} must contain time or TIME column")
    df["time"] = pd.to_datetime(df[time_col])
    if time_col != "time":
        df = df.drop(columns=[time_col])
    df = df.set_index("time").sort_index()
    df = df.replace(-999, np.nan)
    return df


def load_project_series(cfg: SelectionConfig) -> tuple[pd.Series, pd.DataFrame]:
    runoff = _read_time_csv(cfg.runoff_path)
    if cfg.target_col not in runoff.columns:
        raise ValueError(f"{cfg.runoff_path} must contain target column {cfg.target_col}")
    # 上游出库流量由站点数据组织模块并入 runoff 文件，和气候因子一起作为候选外部因子。
    runoff_features = runoff.drop(columns=[cfg.target_col])
    climate_parts = [
        runoff_features,
        _read_time_csv(cfg.oce_path),
        _read_time_csv(cfg.atm_path),
        _read_time_csv(cfg.ext_path),
    ]
    climate_raw = pd.concat(climate_parts, axis=1).sort_index()
    return runoff[cfg.target_col], climate_raw


def impute_climate_train_fit(
    climate_raw: pd.DataFrame,
    train_end_index: int,
    missing_threshold: float,
    max_consecutive_missing: int,
    random_state: int,
) -> pd.DataFrame:
    keep_cols = filter_by_missing_quality(
        climate_raw,
        train_end_index=train_end_index,
        missing_threshold=missing_threshold,
        max_consecutive_missing=max_consecutive_missing,
    )
    climate_clean = climate_raw[keep_cols]
    imputer = IterativeImputer(
        estimator=RandomForestRegressor(
            n_estimators=10,
            n_jobs=-1,
            random_state=random_state,
        ),
        max_iter=10,
        random_state=random_state,
    )
    imputer.fit(climate_clean.iloc[:train_end_index])
    imputed = imputer.transform(climate_clean)
    return pd.DataFrame(imputed, columns=climate_clean.columns, index=climate_clean.index)


def run_adaptive_selection(cfg: SelectionConfig) -> dict[str, object]:
    log("读取径流与候选因子数据...")
    target, climate_raw = load_project_series(cfg)

    full_index = target.index.union(climate_raw.index).sort_values()
    target = target.reindex(full_index)
    climate_raw = climate_raw.reindex(full_index)

    valid_target_index = target.dropna().index
    first_target_index = valid_target_index.min()
    climate_available_index = climate_raw.dropna(how="all").index
    if len(climate_available_index) > 0:
        first_target_index = max(first_target_index, climate_available_index.min())
    last_target_index = valid_target_index.max()
    # 气候资料可能覆盖到更晚月份，但滚动验证只能使用实际存在的入库流量。
    working_target = target.loc[first_target_index:last_target_index]
    working_climate = climate_raw.loc[first_target_index:last_target_index]
    rolling_windows = make_default_rolling_windows(pd.DatetimeIndex(working_target.index))
    if not rolling_windows:
        raise ValueError("当前数据范围不足以构造默认滚动验证窗口")
    first_train_end_time = rolling_windows[0].train_end
    n_train = int(np.searchsorted(working_target.index.values, first_train_end_time.to_datetime64(), side="right"))

    log(
        "滚动验证窗口: "
        + "; ".join(
            f"{w.val_start:%Y-%m}~{(w.val_end - pd.offsets.MonthBegin(1)):%Y-%m}"
            for w in rolling_windows
        )
    )
    log("按训练期缺失率筛选候选因子并拟合填补器...")
    climate_imputed = impute_climate_train_fit(
        working_climate,
        train_end_index=n_train,
        missing_threshold=cfg.missing_threshold,
        max_consecutive_missing=cfg.max_consecutive_missing,
        random_state=cfg.random_state,
    )
    log(f"缺失处理后候选因子数: {climate_imputed.shape[1]}")

    log("计算训练期滞后互信息与相关性初筛得分...")
    scores = score_candidate_factors(
        working_target,
        climate_imputed,
        max_lag=cfg.max_lag,
        train_end_index=n_train,
        random_state=cfg.random_state,
    )
    initial_scores = scores.head(cfg.initial_candidate_count).copy()
    log(f"初筛保留候选因子数: {len(initial_scores)}")

    log("执行因子去冗余...")
    reduced_candidates = remove_redundant_factors(
        initial_scores,
        climate_imputed,
        train_end_index=n_train,
        corr_threshold=cfg.redundancy_corr_threshold,
    )
    log(f"去冗余后候选因子数: {len(reduced_candidates)}")

    # 因子筛选到这里结束。Informer 直接筛选和小规模组合比较由
    # compare_factor_sets.py 执行，避免使用与正式模型不一致的代理模型。
    log("统计初筛和去冗余完成，后续交由 Informer 直接筛选。")
    selected_features = list(reduced_candidates)
    subset_history = pd.DataFrame(
        [{"step": 0, "added_factor": "", "features": cfg.target_col,
          "n_features": 0, "selection_stage": "correlation_and_redundancy"}]
    )
    selected_row = pd.Series({"features": cfg.target_col, "selection_stage": "correlation_and_redundancy"})
    combination_results = pd.DataFrame()
    rolling_window_metrics = pd.DataFrame()
    combination_window_metrics = pd.DataFrame()

    export_adaptive_outputs(
        cfg=cfg,
        target=working_target,
        climate_imputed=climate_imputed,
        scores=scores,
        subset_history=subset_history,
        selected_features=selected_features,
        selected_row=selected_row,
        reduced_candidates=reduced_candidates,
        rolling_window_metrics=rolling_window_metrics,
        combination_results=combination_results,
        combination_window_metrics=combination_window_metrics,
    )
    return {
        "scores": scores,
        "subset_history": subset_history,
        "combination_results": combination_results,
        "selected_features": selected_features,
        "selected_row": selected_row,
        "rolling_window_metrics": rolling_window_metrics,
        "combination_window_metrics": combination_window_metrics,
    }


def export_adaptive_outputs(
    cfg: SelectionConfig,
    target: pd.Series,
    climate_imputed: pd.DataFrame,
    scores: pd.DataFrame,
    subset_history: pd.DataFrame,
    selected_features: list[str],
    selected_row: pd.Series,
    reduced_candidates: list[str],
    rolling_window_metrics: pd.DataFrame | None = None,
    combination_results: pd.DataFrame | None = None,
    combination_window_metrics: pd.DataFrame | None = None,
) -> None:
    os.makedirs(cfg.output_dir, exist_ok=True)
    scores.to_csv(os.path.join(cfg.output_dir, "adaptive_feature_scores.csv"), index=False)
    reduced_series = pd.concat(
        [target.rename(cfg.target_col), climate_imputed[reduced_candidates]],
        axis=1,
    ).reset_index(names="time")
    reduced_series.to_csv(
        os.path.join(cfg.output_dir, "adaptive_reduced_candidate_series.csv"),
        index=False,
    )
    reduced_series.dropna().reset_index(drop=True).to_csv(
        os.path.join(cfg.output_dir, "adaptive_reduced_candidate_series_clean.csv"),
        index=False,
    )

    report_path = os.path.join(cfg.output_dir, "adaptive_feature_selection_report.md")
    with open(report_path, "w", encoding="utf-8") as f:
        f.write("# 自适应因子筛选报告\n\n")
        f.write("## 方法\n\n")
        f.write("本报告由 `adaptive_factor_selection.py` 生成。流程为训练期统计关联初筛和候选因子去冗余；去冗余后的候选因子由 `compare_factor_sets.py` 使用 Informer 直接训练筛选。这里不再使用 RandomForestRegressor 代理模型决定最终训练因子。\n\n")
        f.write("## 配置\n\n")
        f.write(f"- 目标列：`{cfg.target_col}`\n")
        f.write(f"- 训练期缺失率阈值：`{cfg.missing_threshold}`\n")
        f.write(f"- 最大连续缺失长度：`{cfg.max_consecutive_missing}`\n")
        f.write(f"- 最大滞后：`{cfg.max_lag}`\n")
        f.write(f"- 历史窗口：`{cfg.history_window}`\n")
        f.write(f"- 预报步长：`{cfg.forecast_horizon}`\n")
        f.write(f"- 组合搜索最大因子数：`{cfg.combo_max_size}`\n")
        f.write(f"- 组合搜索束宽：`{cfg.combo_beam_width}`\n")
        f.write(f"- 组合搜索输出 Top K：`{cfg.combo_top_k}`\n")
        f.write(f"- 初筛候选数：`{cfg.initial_candidate_count}`\n")
        f.write(f"- 去冗余阈值：`{cfg.redundancy_corr_threshold}`\n")
        f.write(f"- 最大选择因子数：`{cfg.max_selected_features}`\n")
        f.write(f"- 最小 NSE 提升：`{cfg.min_improvement}`\n")
        f.write(f"- RMSE 最大恶化比例：`{cfg.max_rmse_worsen_ratio}`\n")
        f.write(f"- MAE 最大恶化比例：`{cfg.max_mae_worsen_ratio}`\n")
        f.write(f"- R 最大下降：`{cfg.max_r_drop}`\n")
        f.write(f"- abs(PBIAS) 最大恶化百分点：`{cfg.max_abs_pbias_worsen}`\n\n")
        f.write(f"- 最差窗口 NSE 最大下降：`{cfg.max_min_nse_drop}`\n\n")
        f.write("## 去冗余候选集\n\n")
        f.write(f"- 候选因子数：`{len(selected_features)}`\n")
        f.write(f"- 候选因子：`{', '.join(selected_features) if selected_features else '无'}`\n")
        f.write("- 最终训练因子：由 Informer 单因子筛选和小规模组合比较报告确定。\n")
        if "mean_nse" in selected_row:
            f.write(f"- mean NSE：`{float(selected_row['mean_nse']):.6f}`\n")
            f.write(f"- min NSE：`{float(selected_row['min_nse']):.6f}`\n")
            f.write(f"- std NSE：`{float(selected_row['std_nse']):.6f}`\n")
            f.write(f"- mean RMSE：`{float(selected_row['mean_rmse']):.6f}`\n")
            f.write(f"- mean MAE：`{float(selected_row['mean_mae']):.6f}`\n")
            f.write(f"- mean R：`{float(selected_row['mean_r']):.6f}`\n")
            f.write(f"- mean abs(PBIAS)：`{float(selected_row['mean_abs_pbias']):.6f}`\n\n")
        else:
            f.write("- 本阶段不训练代理模型，未生成代理模型评价指标。\n\n")
        f.write("## 去冗余后候选因子\n\n")
        f.write(", ".join(reduced_candidates) + "\n\n")
        f.write("\n## 后续 Informer 筛选\n\n")
        f.write("去冗余后的候选因子将由 Informer 逐个训练，按照验证期 NSE 选出前 6～8 个，再进行小规模组合比较。\n")


def parse_args(argv: Iterable[str] | None = None) -> SelectionConfig:
    parser = argparse.ArgumentParser(description="Adaptive factor selection for monthly inflow forecasting.")
    parser.add_argument("--runoff-path", type=str, default=SelectionConfig.runoff_path)
    parser.add_argument("--oce-path", type=str, default=SelectionConfig.oce_path)
    parser.add_argument("--atm-path", type=str, default=SelectionConfig.atm_path)
    parser.add_argument("--ext-path", type=str, default=SelectionConfig.ext_path)
    parser.add_argument("--output-dir", type=str, default=SelectionConfig.output_dir)
    parser.add_argument("--missing-threshold", type=float, default=0.05)
    parser.add_argument("--max-consecutive-missing", type=int, default=6)
    parser.add_argument("--initial-candidate-count", type=int, default=40)
    parser.add_argument("--max-selected-features", type=int, default=15)
    parser.add_argument("--min-improvement", type=float, default=0.005)
    parser.add_argument("--max-rmse-worsen-ratio", type=float, default=0.02)
    parser.add_argument("--max-mae-worsen-ratio", type=float, default=0.02)
    parser.add_argument("--max-r-drop", type=float, default=0.02)
    parser.add_argument("--max-abs-pbias-worsen", type=float, default=5.0)
    parser.add_argument("--max-min-nse-drop", type=float, default=0.02)
    parser.add_argument("--near-best-tolerance", type=float, default=0.01)
    parser.add_argument("--combo-max-size", type=int, default=4)
    parser.add_argument("--combo-beam-width", type=int, default=8)
    parser.add_argument("--combo-top-k", type=int, default=12)
    parser.add_argument("--combo-n-estimators", type=int, default=40)
    parser.add_argument("--n-estimators", type=int, default=80)
    args = parser.parse_args(list(argv) if argv is not None else None)
    return SelectionConfig(
        runoff_path=args.runoff_path,
        oce_path=args.oce_path,
        atm_path=args.atm_path,
        ext_path=args.ext_path,
        output_dir=args.output_dir,
        missing_threshold=args.missing_threshold,
        max_consecutive_missing=args.max_consecutive_missing,
        initial_candidate_count=args.initial_candidate_count,
        max_selected_features=args.max_selected_features,
        min_improvement=args.min_improvement,
        max_rmse_worsen_ratio=args.max_rmse_worsen_ratio,
        max_mae_worsen_ratio=args.max_mae_worsen_ratio,
        max_r_drop=args.max_r_drop,
        max_abs_pbias_worsen=args.max_abs_pbias_worsen,
        max_min_nse_drop=args.max_min_nse_drop,
        near_best_tolerance=args.near_best_tolerance,
        combo_max_size=args.combo_max_size,
        combo_beam_width=args.combo_beam_width,
        combo_top_k=args.combo_top_k,
        combo_n_estimators=args.combo_n_estimators,
        n_estimators=args.n_estimators,
    )


def main() -> None:
    cfg = parse_args()
    run_adaptive_selection(cfg)


if __name__ == "__main__":
    main()
