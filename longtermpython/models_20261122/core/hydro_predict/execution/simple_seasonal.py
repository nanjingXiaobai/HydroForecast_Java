"""短资料统计模型：仅使用起报前观测，一次生成未来十二个自然月。"""
from __future__ import annotations

import numpy as np
import pandas as pd

METHODS = {"monthly_mean", "log_annual_harmonic"}
MODEL_SCHEMA = "simple-seasonal-1"


def month_start(value) -> pd.Timestamp:
    start = pd.Timestamp(value)
    if pd.isna(start) or start.tzinfo is not None or start != start.to_period("M").to_timestamp():
        raise ValueError("起报时间必须为月初零时")
    return start


def observed_before(frame: pd.DataFrame, start) -> pd.DataFrame:
    """先截断未来资料，再校验实际参与建模的历史，避免读取目标期流量。"""
    if not {"time", "inflow"}.issubset(frame.columns):
        raise ValueError("流量资料必须包含 time、inflow")
    times = pd.to_datetime(frame.time, errors="raise")
    if times.isna().any():
        raise ValueError("流量资料日期缺失，不能静默丢弃该记录")
    history = frame.loc[times < month_start(start), ["time", "inflow"]].copy()
    history["time"] = times.loc[history.index]
    history = history.sort_values("time").reset_index(drop=True)
    index = pd.DatetimeIndex(history.time)
    if (not len(index) or index.hasnans or index.has_duplicates
            or not index.equals(pd.date_range(index[0], index[-1], freq="MS"))):
        raise ValueError("起报前历史必须为连续、无重复的月初资料")
    history["inflow"] = pd.to_numeric(history.inflow, errors="raise")
    if not np.isfinite(history.inflow).all() or (history.inflow <= 0).any():
        raise ValueError("起报前流量必须有限且大于零")
    if index[-1] != month_start(start) - pd.DateOffset(months=1):
        raise ValueError("资料必须更新至起报前一个月")
    return history


def harmonic_design(months) -> np.ndarray:
    angle = 2 * np.pi * (np.asarray(months, dtype=float) - 1) / 12
    return np.column_stack((np.ones(len(angle)), np.sin(angle), np.cos(angle)))


def fit_model(frame: pd.DataFrame, start, method: str) -> dict:
    if method not in METHODS:
        raise ValueError(f"不支持的统计方法：{method}")
    history = observed_before(frame, start)
    counts = history.groupby(history.time.dt.month).inflow.count().reindex(range(1, 13), fill_value=0)
    coefficients = None
    if method == "monthly_mean":
        if (counts == 0).any():
            raise ValueError("历史同月均值方法要求所有十二个自然月都有观测")
        values = history.groupby(history.time.dt.month).inflow.mean().reindex(range(1, 13)).to_numpy()
    else:
        if len(history) < 6:
            raise ValueError("年度周期曲线至少需要六个月观测")
        design = harmonic_design(history.time.dt.month)
        coef, _, rank, _ = np.linalg.lstsq(design, np.log(history.inflow.to_numpy(float)), rcond=None)
        if rank != 3:
            raise ValueError("年度周期曲线参数不可辨识")
        coefficients = coef.tolist()
        # 直接指数还原；不额外做偏差订正、趋势外推或上下限裁剪。
        with np.errstate(over="ignore", under="ignore"):
            values = np.exp(harmonic_design(range(1, 13)) @ coef)
    if not np.isfinite(values).all() or (values <= 0).any():
        raise ValueError("统计模型产生了无效流量")
    return {"schema_version": MODEL_SCHEMA, "method": method, "unit": "m³/s",
            "observations_start": history.time.iloc[0].strftime("%Y-%m-%d"),
            "observations_end": history.time.iloc[-1].strftime("%Y-%m-%d"),
            "observed_month_count": len(history), "forecast_horizon_months": 12,
            "monthly_values": values.tolist(), "monthly_observation_counts": counts.astype(int).tolist(),
            "coefficients": coefficients, "uses_ocean": False, "uses_analogs": False,
            "inference_strategy": "direct_12_months", "seasonal_floor_enabled": False}


def validate_model_parameters(model: dict) -> None:
    """参数与资料范围交叉核对；只增强校验，不改变预测数值。"""
    if model.get("schema_version") != MODEL_SCHEMA or model.get("method") not in METHODS:
        raise ValueError("统计模型格式或方法不兼容")
    if (model.get("forecast_horizon_months") != 12 or model.get("unit") != "m³/s"
            or model.get("inference_strategy") != "direct_12_months"
            or any(model.get(flag) is not False for flag in ("uses_ocean", "uses_analogs", "seasonal_floor_enabled"))):
        raise ValueError("统计模型预测范围、单位或算法开关不符合约定")
    values = np.asarray(model["monthly_values"], dtype=float)
    counts = np.asarray(model["monthly_observation_counts"], dtype=float)
    if (values.shape != (12,) or counts.shape != (12,) or not np.isfinite(values).all()
            or not np.isfinite(counts).all() or (values <= 0).any() or (counts < 0).any()
            or (counts != np.floor(counts)).any()):
        raise ValueError("统计模型月参数无效")
    begin, end = month_start(model["observations_start"]), month_start(model["observations_end"])
    if begin > end:
        raise ValueError("统计模型观测日期范围无效")
    months = pd.date_range(begin, end, freq="MS")
    expected = np.bincount(months.month.to_numpy(), minlength=13)[1:]
    if type(model.get("observed_month_count")) is not int or model["observed_month_count"] != len(months):
        raise ValueError("统计模型观测数量与日期范围不一致")
    if not np.array_equal(counts, expected):
        raise ValueError("统计模型同月样本数与观测日期范围不一致")
    if model["method"] == "monthly_mean":
        if (counts == 0).any() or model.get("coefficients") is not None:
            raise ValueError("同月均值模型缺少自然月或含不应出现的曲线参数")
    else:
        coef = np.asarray(model.get("coefficients"), dtype=float)
        if coef.shape != (3,) or not np.isfinite(coef).all() or len(months) < 6:
            raise ValueError("年度周期曲线参数无效")
        with np.errstate(over="ignore", under="ignore"):
            restored = np.exp(harmonic_design(range(1, 13)) @ coef)
        if not np.isfinite(restored).all() or not np.allclose(restored, values, rtol=1e-12, atol=0):
            raise ValueError("年度周期参数与十二个月流量不一致")


def forecast_from_model(model: dict, start) -> pd.DataFrame:
    start = month_start(start)
    validate_model_parameters(model)
    if start != month_start(model["observations_end"]) + pd.DateOffset(months=1):
        raise ValueError("请使用截至本次起报前一个月的资料重新生成统计参数")
    values = np.asarray(model["monthly_values"], dtype=float)
    counts = np.asarray(model["monthly_observation_counts"], dtype=int)
    future = pd.date_range(start, periods=12, freq="MS")
    indices = future.month.to_numpy() - 1
    return pd.DataFrame({"forecast_month": future, "forecast": values[indices],
                         "historical_same_month_count": counts[indices],
                         "unobserved_calendar_month": counts[indices] == 0,
                         "method": model["method"], "unit": "m³/s"})
