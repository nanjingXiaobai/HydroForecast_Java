from pathlib import Path
import numpy as np
import pandas as pd
from matplotlib import pyplot as plt
from ..kernel.bundle import write_json
from .evaluation import attach_errors


ANALOG_STATIONS = {"murong", "changhai", "ertan"}
RANK_LABELS = {1: "第一历史相似过程", 2: "第二历史相似过程", 3: "第三历史相似过程"}


def write_ranked_analog_outputs(similar, similar_future, output_dir, station, start):
    """保留筛选内核的原始名次，提供原三站前端展示用的有序数据。"""
    if station["station_id"] not in ANALOG_STATIONS:
        return
    start = pd.Timestamp(start)
    payload = {"schema_version": 1, "station_id": station["station_id"],
               "forecast_start": start.strftime("%Y-%m"), "forecast_horizon_months": 12,
               "status": "available" if not similar.empty else "unavailable",
               "ranking_rule": "distance_ascending", "lower_distance_more_similar": True,
               "processes": []}
    if not similar.empty:
        ordered = similar.sort_values("rank")
        if ordered["rank"].tolist() != [1, 2, 3]:
            raise ValueError("原三站相似过程名次必须为唯一的 1、2、3")
        distances = ordered.distance.to_numpy(float)
        weights = ordered.weight.to_numpy(float)
        if (not np.isfinite(distances).all() or (distances < 0).any()
                or (np.diff(distances) < 0).any() or not np.isfinite(weights).all()
                or (weights < 0).any() or not np.isclose(weights.sum(), 1)):
            raise ValueError("相似过程距离、原始排序或融合权重异常")
        targets = pd.date_range(start, periods=12, freq="MS")
        for item in ordered.to_dict("records"):
            rank = int(item["rank"])
            historical_start = pd.Timestamp(item["analog_start"])
            historical_months = pd.date_range(historical_start, periods=12, freq="MS")
            group = similar_future.loc[similar_future["rank"] == rank].sort_values("forecast_step")
            if (group.forecast_step.tolist() != list(range(1, 13))
                    or not (group.analog_start == item["analog_start"]).all()
                    or not np.array_equal(pd.to_datetime(group.forecast_month).to_numpy(), historical_months.to_numpy())
                    or not np.isfinite(group.inflow.to_numpy(float)).all()):
                raise ValueError(f"第 {rank} 历史相似过程的十二个月曲线不完整或归属不一致")
            payload["processes"].append({"rank": rank, "rank_label": RANK_LABELS[rank],
                "analog_year": historical_start.year, "analog_start": item["analog_start"],
                "analog_end": historical_months[-1].strftime("%Y-%m"),
                "distance": float(item["distance"]), "weight": float(item["weight"]), "unit": "m³/s",
                "curve": [{"forecast_step": step, "forecast_month": target.strftime("%Y-%m"),
                           "historical_month": historical.strftime("%Y-%m"), "inflow": float(value)}
                          for step, (target, historical, value) in enumerate(
                              zip(targets, historical_months, group.inflow), start=1)]})
    write_json(Path(output_dir) / "analog_rankings.json", payload)

def write_forecast_outputs(result, similar_future, output_dir, station, start):
    pred_len=len(result)
    actual=result['actual_inflow'].to_numpy()
    corrected=result['corrected_forecast'].to_numpy()
    base_informer=result['informer_forecast'].to_numpy()
    result=attach_errors(result)
    result.to_csv(output_dir / "forecast_prediction.csv", index=False, encoding="utf-8-sig")
    if not station.get('_save_plots',True):
        return
    plt.rcParams["font.sans-serif"] = ["Microsoft YaHei", "SimHei", "Arial"]
    plt.rcParams["axes.unicode_minus"] = False
    fig, ax = plt.subplots(figsize=(12, 6.5), dpi=160)
    if np.isfinite(actual).any():
        ax.plot(result["forecast_month"], actual, marker="o", linewidth=2.4, label="实测入库流量")
    ax.plot(result["forecast_month"], corrected, marker="o", linewidth=2.4,
            label="统计模型预报" if station.get('model_type')=='simple_seasonal' else "最终订正预报")
    if np.isfinite(base_informer).any():
        ax.plot(result["forecast_month"], base_informer, linestyle="--", linewidth=1.2, label="基础 Informer 预报")
    context=station.get('_statistics_context',{})
    label='非独立拟合对照' if context.get('uses_observations_on_or_after_origin') else (
        'backtest' if station.get('run_mode')=='backtest' or context.get('case_type')=='historical_backtest' else '预报')
    if station.get('_case_status')=='insufficient_history': label='资料不足，仅展示实况'
    ax.set_title(f"{station.get('station_name', station['station_id'])}：{start:%Y-%m} 起报 {pred_len} 个月（{label}）")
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
                label=f"{RANK_LABELS.get(int(rank), f'第 {rank} 历史相似过程')}（{analog_start} 起）",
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
