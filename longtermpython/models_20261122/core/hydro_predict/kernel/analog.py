import numpy as np
import pandas as pd
from sklearn.preprocessing import StandardScaler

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
