"""
Repeated-seed Informer comparison for selected factor combinations.

The experiment keeps model hyperparameters and data splits fixed. Only the
random seed changes, so the results measure training stability rather than
hyperparameter tuning.
"""

from __future__ import annotations

import argparse
import os
import time

import numpy as np
import pandas as pd
import torch
from torch.utils.data import DataLoader

from adaptive_factor_selection import dataframe_to_markdown_table
from compare_factor_sets import (
    FactorExperiment,
    FlexibleInformerDataset,
    build_model_for_feature_count,
    collect_real_prediction_events,
    regression_event_metrics,
    train_one_experiment,
)

_SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))


def log(message: str) -> None:
    print(f"[{time.strftime('%H:%M:%S')}] {message}")


def parse_seed_list(raw: str) -> list[int]:
    seeds = [int(item.strip()) for item in raw.split(",") if item.strip()]
    if not seeds:
        raise ValueError("seed list is empty")
    return seeds


def default_top3_experiments(model_dir: str, data_path: str) -> list[FactorExperiment]:
    return [
        FactorExperiment(
            name="combo_a51_a33_a25_b13",
            data_path=data_path,
            checkpoint_path=os.path.join(model_dir, "placeholder.pth"),
            feature_cols=["inflow", "A51", "A33", "A25", "B13"],
        ),
        FactorExperiment(
            name="combo_a51_a33_a25_a50",
            data_path=data_path,
            checkpoint_path=os.path.join(model_dir, "placeholder.pth"),
            feature_cols=["inflow", "A51", "A33", "A25", "A50"],
        ),
        FactorExperiment(
            name="combo_a51_a25_c2_a50",
            data_path=data_path,
            checkpoint_path=os.path.join(model_dir, "placeholder.pth"),
            feature_cols=["inflow", "A51", "A25", "C2", "A50"],
        ),
    ]


def aggregate_seed_results(results: pd.DataFrame) -> pd.DataFrame:
    metric_cols = [
        "val_nse",
        "val_rmse",
        "val_mae",
        "val_r",
        "val_pbias",
        "test_nse",
        "test_rmse",
        "test_mae",
        "test_r",
        "test_pbias",
    ]
    rows: list[dict[str, float | int | str]] = []
    for name, group in results.groupby("name", sort=False):
        first = group.iloc[0]
        row: dict[str, float | int | str] = {
            "name": name,
            "external_factor_count": int(first["external_factor_count"]),
            "features": str(first["features"]),
            "runs": int(len(group)),
        }
        for metric in metric_cols:
            values = group[metric].to_numpy(dtype=float)
            row[f"{metric}_mean"] = float(np.mean(values))
            row[f"{metric}_std"] = float(np.std(values, ddof=0))
            if metric in {"val_nse", "val_r", "test_nse", "test_r"}:
                row[f"{metric}_worst"] = float(np.min(values))
            elif metric in {"val_pbias", "test_pbias"}:
                row[f"{metric}_worst_abs"] = float(np.max(np.abs(values)))
            else:
                row[f"{metric}_worst"] = float(np.max(values))
        rows.append(row)
    summary = pd.DataFrame(rows)
    return summary.sort_values(
        ["test_nse_mean", "test_rmse_mean", "test_mae_mean", "test_pbias_mean"],
        ascending=[False, True, True, True],
    ).reset_index(drop=True)


def write_multi_seed_report(detail: pd.DataFrame, summary: pd.DataFrame, output_path: str) -> None:
    summary_cols = [
        "name",
        "external_factor_count",
        "runs",
        "features",
        "test_nse_mean",
        "test_nse_std",
        "test_nse_worst",
        "test_rmse_mean",
        "test_rmse_std",
        "test_mae_mean",
        "test_mae_std",
        "test_r_mean",
        "test_r_std",
        "test_pbias_mean",
        "test_pbias_std",
        "test_pbias_worst_abs",
    ]
    detail_cols = [
        "name",
        "seed",
        "best_epoch",
        "best_val_scaled_mse",
        "val_nse",
        "val_rmse",
        "val_mae",
        "val_r",
        "val_pbias",
        "test_nse",
        "test_rmse",
        "test_mae",
        "test_r",
        "test_pbias",
    ]
    with open(output_path, "w", encoding="utf-8") as f:
        f.write("# 多随机种子稳定性验证报告\n\n")
        f.write("## 实验说明\n\n")
        f.write(
            "本实验固定数据划分、模型结构和训练超参数，只改变随机种子，"
            "用于判断候选因子组合的正式 Informer 训练结果是否稳定。\n\n"
        )
        f.write("## 汇总结果\n\n")
        f.write(dataframe_to_markdown_table(summary[summary_cols]))
        f.write("\n\n")
        f.write("## 每次训练明细\n\n")
        f.write(dataframe_to_markdown_table(detail[detail_cols]))
        f.write("\n")


def evaluate_existing_checkpoint(
    experiment: FactorExperiment,
    seq_len: int,
    label_len: int,
    pred_len: int,
    batch_size: int,
    device: torch.device,
) -> dict[str, float | str | int]:
    train_set = FlexibleInformerDataset(
        experiment.data_path,
        seq_len,
        label_len,
        pred_len,
        set_type="train",
        feature_cols=experiment.feature_cols,
    )
    val_set = FlexibleInformerDataset(
        experiment.data_path,
        seq_len,
        label_len,
        pred_len,
        set_type="val",
        scaler=train_set.scaler,
        feature_cols=train_set.feature_cols,
    )
    test_set = FlexibleInformerDataset(
        experiment.data_path,
        seq_len,
        label_len,
        pred_len,
        set_type="test",
        scaler=train_set.scaler,
        feature_cols=train_set.feature_cols,
    )
    val_loader = DataLoader(val_set, batch_size=batch_size, shuffle=False, drop_last=False)
    test_loader = DataLoader(test_set, batch_size=batch_size, shuffle=False, drop_last=False)
    target_idx = train_set.feature_cols.index("inflow")
    _, model = build_model_for_feature_count(len(train_set.feature_cols), seq_len, label_len, pred_len)
    model = model.to(device)
    checkpoint = torch.load(experiment.checkpoint_path, map_location=device, weights_only=False)
    model.load_state_dict(checkpoint["model_state_dict"])
    val_true, val_pred = collect_real_prediction_events(model, val_loader, device, label_len, pred_len, target_idx, train_set.scaler)
    test_true, test_pred = collect_real_prediction_events(model, test_loader, device, label_len, pred_len, target_idx, train_set.scaler)
    val_metrics = regression_event_metrics(val_true, val_pred, val_set.forecast_start_times())
    test_metrics = regression_event_metrics(test_true, test_pred, test_set.forecast_start_times())

    result: dict[str, float | str | int] = {
        "name": experiment.name,
        "data_path": experiment.data_path,
        "checkpoint_path": experiment.checkpoint_path,
        "feature_count": len(train_set.feature_cols),
        "external_factor_count": len(train_set.feature_cols) - 1,
        "features": ",".join(train_set.feature_cols),
        "best_epoch": int(checkpoint.get("epoch", 0)),
        "best_val_scaled_mse": float(checkpoint.get("best_val_loss", float("nan"))),
    }
    for key, value in val_metrics.items():
        result[f"val_{key}"] = value
    for key, value in test_metrics.items():
        result[f"test_{key}"] = value
    return result


def save_progress(detail: pd.DataFrame, result_dir: str) -> None:
    summary = aggregate_seed_results(detail)
    detail_path = os.path.join(result_dir, "multi_seed_factor_comparison_detail.csv")
    summary_path = os.path.join(result_dir, "multi_seed_factor_comparison_summary.csv")
    report_path = os.path.join(result_dir, "multi_seed_factor_comparison_report.md")
    detail.to_csv(detail_path, index=False)
    summary.to_csv(summary_path, index=False)
    write_multi_seed_report(detail, summary, report_path)


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Run repeated-seed Informer comparison for top factor combos.")
    parser.add_argument("--seeds", type=str, default="1,2,3,4,5")
    parser.add_argument("--epochs", type=int, default=50)
    parser.add_argument("--patience", type=int, default=5)
    parser.add_argument("--batch-size", type=int, default=32)
    parser.add_argument("--lr", type=float, default=1e-4)
    return parser.parse_args()


def main() -> None:
    args = parse_args()
    seeds = parse_seed_list(args.seeds)
    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    log(f"使用设备: {device}")
    log(f"随机种子列表: {seeds}")

    model_dir = os.path.join(_SCRIPT_DIR, "model_murong", "multi_seed")
    result_dir = os.path.join(_SCRIPT_DIR, "result_murong")
    data_path = os.path.join(_SCRIPT_DIR, "factor_murong", "adaptive_reduced_candidate_series_clean.csv")
    os.makedirs(model_dir, exist_ok=True)
    os.makedirs(result_dir, exist_ok=True)

    experiments = default_top3_experiments(model_dir, data_path)
    detail_path = os.path.join(result_dir, "multi_seed_factor_comparison_detail.csv")
    existing_detail = pd.read_csv(detail_path) if os.path.exists(detail_path) else pd.DataFrame()
    results: list[dict[str, float | str | int]] = existing_detail.to_dict("records") if not existing_detail.empty else []
    completed = {
        (str(row["name"]), int(row["seed"]))
        for _, row in existing_detail.iterrows()
    } if not existing_detail.empty else set()

    for experiment in experiments:
        for seed in seeds:
            if (experiment.name, seed) in completed:
                log(f"跳过已完成: {experiment.name}, seed={seed}")
                continue
            checkpoint_path = os.path.join(model_dir, f"{experiment.name}_seed{seed}.pth")
            seeded_experiment = FactorExperiment(
                name=experiment.name,
                data_path=experiment.data_path,
                checkpoint_path=checkpoint_path,
                feature_cols=experiment.feature_cols,
            )
            if os.path.exists(checkpoint_path):
                log(f"加载已有 checkpoint 并评估: {experiment.name}, seed={seed}")
                result = evaluate_existing_checkpoint(
                    seeded_experiment,
                    seq_len=12,
                    label_len=12,
                    pred_len=12,
                    batch_size=args.batch_size,
                    device=device,
                )
            else:
                log(f"开始训练: {experiment.name}, seed={seed}")
                result = train_one_experiment(
                    seeded_experiment,
                    seq_len=12,
                    label_len=12,
                    pred_len=12,
                    batch_size=args.batch_size,
                    epochs=args.epochs,
                    patience=args.patience,
                    lr=args.lr,
                    device=device,
                    seed=seed,
                )
            result["seed"] = seed
            results.append(result)
            completed.add((experiment.name, seed))
            save_progress(pd.DataFrame(results), result_dir)

    detail = pd.DataFrame(results)
    summary = aggregate_seed_results(detail)
    summary_path = os.path.join(result_dir, "multi_seed_factor_comparison_summary.csv")
    report_path = os.path.join(result_dir, "multi_seed_factor_comparison_report.md")
    detail.to_csv(detail_path, index=False)
    summary.to_csv(summary_path, index=False)
    write_multi_seed_report(detail, summary, report_path)
    log(f"多随机种子明细已保存: {detail_path}")
    log(f"多随机种子汇总已保存: {summary_path}")
    print(
        summary[
            [
                "name",
                "runs",
                "test_nse_mean",
                "test_nse_std",
                "test_nse_worst",
                "test_rmse_mean",
                "test_mae_mean",
                "test_pbias_mean",
                "test_pbias_worst_abs",
            ]
        ].to_string(index=False)
    )


if __name__ == "__main__":
    main()
