"""Station data assembly helpers used by training and prediction."""

from __future__ import annotations

from pathlib import Path

import pandas as pd


def read_monthly_series(path: str | Path, value_name: str) -> pd.DataFrame:
    """Read a monthly series and normalize it to ``time`` plus one value column."""
    path = Path(path)
    frame = pd.read_csv(path)
    time_col = "time" if "time" in frame.columns else "TIME" if "TIME" in frame.columns else None
    if time_col is None:
        raise ValueError(f"{path} 必须包含 time 或 TIME 列")
    if value_name not in frame.columns:
        raise ValueError(f"{path} 必须包含 {value_name} 列")
    result = frame[[time_col, value_name]].copy()
    if time_col != "time":
        result = result.rename(columns={time_col: "time"})
    result["time"] = pd.to_datetime(result["time"])
    # Excel 导出的 CSV 可能在文件尾部带有完全空白行，这些行不属于时间序列。
    result = result.loc[result["time"].notna()].copy()
    result = result.sort_values("time")
    if result["time"].duplicated().any():
        duplicated = result.loc[result["time"].duplicated(), "time"].dt.strftime("%Y-%m").tolist()
        raise ValueError(f"{path} 存在重复月份: {duplicated[:5]}")
    result[value_name] = pd.to_numeric(result[value_name], errors="coerce")
    return result


def assemble_station_input(
    runoff_path: str | Path,
    output_path: str | Path,
    upstream_dir: str | Path | None = None,
    upstream_stations: list[dict] | None = None,
    use_upstream_flow: bool = False,
) -> dict[str, object]:
    """Build the station input on the station's own inflow time axis.

    Upstream series are left-joined. No global inner join is performed, so the
    station timeline is preserved. Downstream training code decides which
    history windows have complete upstream observations.
    """
    base = read_monthly_series(runoff_path, "inflow")
    upstream_stations = upstream_stations or []
    if use_upstream_flow:
        if upstream_dir is None:
            raise ValueError("非龙头电站必须配置 upstream_dir")
        upstream_dir = Path(upstream_dir)
        for item in upstream_stations:
            station_id = str(item["station_id"])
            file_name = str(item["file_name"])
            path = upstream_dir / file_name
            if not path.is_file():
                raise FileNotFoundError(f"上游电站 {station_id} 的文件不存在: {path}")
            column = str(item.get("feature_name", f"{station_id}_outflow"))
            upstream = read_monthly_series(path, str(item.get("value_column", "outflow")))
            upstream = upstream.rename(columns={str(item.get("value_column", "outflow")): column})
            base = base.merge(upstream, on="time", how="left", validate="one_to_one")

    base = base.sort_values("time").reset_index(drop=True)
    output_path = Path(output_path)
    output_path.parent.mkdir(parents=True, exist_ok=True)
    base.to_csv(output_path, index=False, encoding="utf-8-sig")
    return {
        "path": str(output_path),
        "rows": int(len(base)),
        "start": str(base["time"].min().date()),
        "end": str(base["time"].max().date()),
        "features": [column for column in base.columns if column != "time"],
    }


def first_complete_upstream_month(
    frame: pd.DataFrame,
    upstream_columns: list[str],
    history_window: int,
) -> pd.Timestamp | None:
    """Return the first month whose preceding history window is complete."""
    if not upstream_columns:
        return pd.Timestamp(frame["time"].min())
    values = frame[upstream_columns].notna().all(axis=1)
    complete = values.rolling(history_window, min_periods=history_window).sum() == history_window
    indices = frame.index[complete]
    if len(indices) == 0:
        return None
    return pd.Timestamp(frame.loc[indices[0], "time"])


def merge_upstream_features(
    data_path: str | Path,
    output_path: str | Path,
    upstream_dir: str | Path,
    upstream_stations: list[dict],
) -> dict[str, object]:
    """Merge upstream series into an already prepared feature dataset."""
    frame = pd.read_csv(data_path)
    if "time" not in frame.columns:
        raise ValueError(f"{data_path} 必须包含 time 列")
    frame["time"] = pd.to_datetime(frame["time"])
    upstream_dir = Path(upstream_dir)
    for item in upstream_stations:
        feature_name = str(item.get("feature_name", f"{item['station_id']}_outflow"))
        if feature_name in frame.columns:
            continue
        value_column = str(item.get("value_column", "outflow"))
        source = read_monthly_series(upstream_dir / str(item["file_name"]), value_column)
        source = source.rename(columns={value_column: feature_name})
        frame = frame.merge(source, on="time", how="left", validate="one_to_one")
    output_path = Path(output_path)
    output_path.parent.mkdir(parents=True, exist_ok=True)
    frame.sort_values("time").to_csv(output_path, index=False, encoding="utf-8-sig")
    return {"path": str(output_path), "rows": int(len(frame)), "features": list(frame.columns)}
