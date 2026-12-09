"""Use Informer directly for factor screening and small combination comparison."""

from __future__ import annotations

import argparse
import os
import sys
import time
from dataclasses import asdict, dataclass
from typing import Optional

import numpy as np
import pandas as pd
import torch
import torch.nn as nn
from sklearn.preprocessing import StandardScaler
from torch.utils.data import DataLoader, Dataset

_SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if _SCRIPT_DIR not in sys.path:
    sys.path.insert(0, _SCRIPT_DIR)

from adaptive_factor_selection import (
    dataframe_to_markdown_table,
    forecast_event_metric_table,
    forecast_event_metrics,
    mae,
    nse,
    pbias,
    rmse,
    safe_corr,
    summarize_event_metrics_by_start_month,
)
from model_informer import Informer
from train import InformerConfig, build_dec_inp


def log(message: str) -> None:
    print(f"[{time.strftime('%H:%M:%S')}] {message}")


class FlexibleInformerDataset(Dataset):
    """Informer dataset without the old fixed 21-feature restriction."""

    def __init__(
        self,
        data_path: str,
        seq_len: int,
        label_len: int,
        pred_len: int,
        target: str = "inflow",
        scale: bool = True,
        set_type: str = "train",
        train_ratio: float = 0.7,
        val_ratio: float = 0.15,
        scaler: Optional[StandardScaler] = None,
        feature_cols: Optional[list[str]] = None,
    ) -> None:
        super().__init__()
        self.seq_len = seq_len
        self.label_len = label_len
        self.pred_len = pred_len
        self.target = target
        self.scale = scale
        self.set_type = set_type

        df = pd.read_csv(data_path)
        if "time" not in df.columns:
            raise ValueError("CSV 必须包含 time 列")
        if target not in df.columns:
            raise ValueError(f"CSV 必须包含目标列 {target}")
        df["time"] = pd.to_datetime(df["time"])
        df = df.sort_values("time").reset_index(drop=True)

        if feature_cols is None:
            feature_cols = [c for c in df.columns if c != "time"]
        self.feature_cols = list(feature_cols)
        if target not in self.feature_cols:
            raise ValueError(f"feature_cols 必须包含目标列 {target}")

        self.data = df[self.feature_cols].values.astype(np.float64)
        self.time = df["time"]
        n = len(df)
        n_train = int(n * train_ratio)
        n_val = int(n * val_ratio)
        n_test = n - n_train - n_val
        if n_test <= 0:
            raise ValueError("测试集为空，请调整数据长度或划分比例")
        self.border_start, self.border_end = self._borders(n_train, n_val, n_test, set_type)
        if set_type != "train":
            self.border_start = self.border_start - seq_len

        self.scaler: Optional[StandardScaler] = None
        if scale:
            if set_type == "train":
                self.scaler = StandardScaler()
                self.scaler.fit(self.data[self.border_start : self.border_end])
            else:
                if scaler is None:
                    raise ValueError("验证/测试集必须传入训练集 scaler")
                self.scaler = scaler
            self.data = self.scaler.transform(self.data).astype(np.float32)
        else:
            self.data = self.data.astype(np.float32)

        self._len = min(self.border_end, n) - self.border_start - seq_len - pred_len + 1
        if self._len <= 0:
            raise ValueError(
                f"有效样本数为 0: set={set_type}, border=[{self.border_start},{self.border_end}), "
                f"n={n}, seq_len={seq_len}, pred_len={pred_len}"
            )

        months = self.time.dt.month.to_numpy(dtype=np.float32)
        self.time_mark = ((months - 1.0) / 11.0).reshape(-1, 1)

    @staticmethod
    def _borders(n_train: int, n_val: int, n_test: int, set_type: str) -> tuple[int, int]:
        if set_type == "train":
            return 0, n_train
        if set_type == "val":
            return n_train, n_train + n_val
        if set_type == "test":
            return n_train + n_val, n_train + n_val + n_test
        raise ValueError(f"未知 set_type: {set_type}")

    def __len__(self) -> int:
        return self._len

    def forecast_start_times(self) -> pd.DatetimeIndex:
        starts = [
            self.time.iloc[self.border_start + i + self.seq_len]
            for i in range(self._len)
        ]
        return pd.DatetimeIndex(starts)

    def __getitem__(self, index: int):
        if index < 0 or index >= self._len:
            raise IndexError(index)
        s_begin = self.border_start + index
        s_end = s_begin + self.seq_len
        r_begin = s_end - self.label_len
        r_end = r_begin + self.label_len + self.pred_len
        return (
            torch.from_numpy(self.data[s_begin:s_end]),
            torch.from_numpy(self.data[r_begin:r_end]),
            torch.from_numpy(self.time_mark[s_begin:s_end].copy()),
            torch.from_numpy(self.time_mark[r_begin:r_end].copy()),
        )


def inverse_target_values(values: np.ndarray, scaler: StandardScaler, target_idx: int) -> np.ndarray:
    return values * scaler.scale_[target_idx] + scaler.mean_[target_idx]


def regression_metrics(actual: np.ndarray, predicted: np.ndarray) -> dict[str, float]:
    return {
        "nse": nse(actual, predicted),
        "rmse": rmse(actual, predicted),
        "mae": mae(actual, predicted),
        "r": safe_corr(actual, predicted),
        "pbias": pbias(actual, predicted),
    }


def regression_event_metrics(
    actual: np.ndarray,
    predicted: np.ndarray,
    forecast_starts: pd.DatetimeIndex,
) -> dict[str, float]:
    return forecast_event_metrics(actual, predicted, forecast_starts)


def build_model_for_feature_count(feature_count: int, seq_len: int, label_len: int, pred_len: int) -> tuple[InformerConfig, Informer]:
    cfg = InformerConfig(
        enc_in=feature_count,
        dec_in=feature_count,
        c_out=1,
        seq_len=seq_len,
        label_len=label_len,
        pred_len=pred_len,
        d_model=128,
        n_heads=8,
        e_layers=2,
        d_layers=1,
        d_ff=256,
        factor=5,
        distil=True,
        dropout=0.1,
        time_feat_dim=1,
    )
    return cfg, Informer(
        enc_in=cfg.enc_in,
        dec_in=cfg.dec_in,
        c_out=cfg.c_out,
        seq_len=cfg.seq_len,
        label_len=cfg.label_len,
        pred_len=cfg.pred_len,
        factor=cfg.factor,
        d_model=cfg.d_model,
        n_heads=cfg.n_heads,
        e_layers=cfg.e_layers,
        d_layers=cfg.d_layers,
        d_ff=cfg.d_ff,
        dropout=cfg.dropout,
        attn=cfg.attn,
        activation=cfg.activation,
        output_attention=cfg.output_attention,
        distil=cfg.distil,
        time_feat_dim=cfg.time_feat_dim,
    )


def run_epoch(
    model: nn.Module,
    loader: DataLoader,
    optimizer: torch.optim.Optimizer,
    criterion: nn.Module,
    device: torch.device,
    label_len: int,
    pred_len: int,
    target_idx: int,
) -> float:
    model.train()
    total = 0.0
    count = 0
    for batch_x, batch_y, batch_x_mark, batch_y_mark in loader:
        batch_x = batch_x.to(device)
        batch_y = batch_y.to(device)
        batch_x_mark = batch_x_mark.to(device)
        batch_y_mark = batch_y_mark.to(device)
        dec_inp = build_dec_inp(batch_y, label_len, pred_len)
        optimizer.zero_grad(set_to_none=True)
        outputs = model(batch_x, batch_x_mark, dec_inp, batch_y_mark)
        loss = criterion(outputs[:, -pred_len:, 0], batch_y[:, label_len : label_len + pred_len, target_idx])
        loss.backward()
        optimizer.step()
        total += float(loss.item())
        count += 1
    return total / max(count, 1)


@torch.no_grad()
def evaluate_scaled_loss(
    model: nn.Module,
    loader: DataLoader,
    criterion: nn.Module,
    device: torch.device,
    label_len: int,
    pred_len: int,
    target_idx: int,
) -> float:
    model.eval()
    total = 0.0
    count = 0
    for batch_x, batch_y, batch_x_mark, batch_y_mark in loader:
        batch_x = batch_x.to(device)
        batch_y = batch_y.to(device)
        batch_x_mark = batch_x_mark.to(device)
        batch_y_mark = batch_y_mark.to(device)
        dec_inp = build_dec_inp(batch_y, label_len, pred_len)
        outputs = model(batch_x, batch_x_mark, dec_inp, batch_y_mark)
        loss = criterion(outputs[:, -pred_len:, 0], batch_y[:, label_len : label_len + pred_len, target_idx])
        total += float(loss.item())
        count += 1
    return total / max(count, 1)


@torch.no_grad()
def collect_real_predictions(
    model: nn.Module,
    loader: DataLoader,
    device: torch.device,
    label_len: int,
    pred_len: int,
    target_idx: int,
    scaler: StandardScaler,
) -> tuple[np.ndarray, np.ndarray]:
    model.eval()
    preds: list[np.ndarray] = []
    trues: list[np.ndarray] = []
    for batch_x, batch_y, batch_x_mark, batch_y_mark in loader:
        batch_x = batch_x.to(device)
        batch_y = batch_y.to(device)
        batch_x_mark = batch_x_mark.to(device)
        batch_y_mark = batch_y_mark.to(device)
        dec_inp = build_dec_inp(batch_y, label_len, pred_len)
        outputs = model(batch_x, batch_x_mark, dec_inp, batch_y_mark)
        pred_scaled = outputs[:, -pred_len:, 0].cpu().numpy().reshape(-1)
        true_scaled = batch_y[:, label_len : label_len + pred_len, target_idx].cpu().numpy().reshape(-1)
        preds.append(inverse_target_values(pred_scaled, scaler, target_idx))
        trues.append(inverse_target_values(true_scaled, scaler, target_idx))
    return np.concatenate(trues), np.concatenate(preds)


@torch.no_grad()
def collect_real_prediction_events(
    model: nn.Module,
    loader: DataLoader,
    device: torch.device,
    label_len: int,
    pred_len: int,
    target_idx: int,
    scaler: StandardScaler,
) -> tuple[np.ndarray, np.ndarray]:
    model.eval()
    preds: list[np.ndarray] = []
    trues: list[np.ndarray] = []
    for batch_x, batch_y, batch_x_mark, batch_y_mark in loader:
        batch_x = batch_x.to(device)
        batch_y = batch_y.to(device)
        batch_x_mark = batch_x_mark.to(device)
        batch_y_mark = batch_y_mark.to(device)
        dec_inp = build_dec_inp(batch_y, label_len, pred_len)
        outputs = model(batch_x, batch_x_mark, dec_inp, batch_y_mark)
        pred_scaled = outputs[:, -pred_len:, 0].cpu().numpy()
        true_scaled = batch_y[:, label_len : label_len + pred_len, target_idx].cpu().numpy()
        preds.append(inverse_target_values(pred_scaled, scaler, target_idx))
        trues.append(inverse_target_values(true_scaled, scaler, target_idx))
    return np.vstack(trues), np.vstack(preds)


@dataclass
class FactorExperiment:
    name: str
    data_path: str
    checkpoint_path: str
    feature_cols: Optional[list[str]] = None


def train_one_experiment(
    experiment: FactorExperiment,
    seq_len: int,
    label_len: int,
    pred_len: int,
    batch_size: int,
    epochs: int,
    patience: int,
    lr: float,
    device: torch.device,
    seed: int,
    event_output_dir: Optional[str] = None,
) -> dict[str, float | str | int]:
    torch.manual_seed(seed)
    np.random.seed(seed)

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
    train_loader = DataLoader(train_set, batch_size=batch_size, shuffle=True, drop_last=False)
    train_eval_loader = DataLoader(train_set, batch_size=batch_size, shuffle=False, drop_last=False)
    val_loader = DataLoader(val_set, batch_size=batch_size, shuffle=False, drop_last=False)
    test_loader = DataLoader(test_set, batch_size=batch_size, shuffle=False, drop_last=False)

    target_idx = train_set.feature_cols.index("inflow")
    cfg, model = build_model_for_feature_count(len(train_set.feature_cols), seq_len, label_len, pred_len)
    model = model.to(device)
    optimizer = torch.optim.Adam(model.parameters(), lr=lr)
    criterion = nn.MSELoss()

    best_val = float("inf")
    best_epoch = 0
    bad_epochs = 0
    os.makedirs(os.path.dirname(experiment.checkpoint_path), exist_ok=True)
    for epoch in range(1, epochs + 1):
        train_loss = run_epoch(model, train_loader, optimizer, criterion, device, label_len, pred_len, target_idx)
        val_loss = evaluate_scaled_loss(model, val_loader, criterion, device, label_len, pred_len, target_idx)
        log(f"{experiment.name} | Epoch {epoch:03d} | train_loss={train_loss:.6f} | val_loss={val_loss:.6f}")
        if val_loss < best_val - 1e-12:
            best_val = val_loss
            best_epoch = epoch
            bad_epochs = 0
            torch.save(
                {
                    "experiment_name": experiment.name,
                    "model_name": "Informer",
                    "model_state_dict": model.state_dict(),
                    "cfg_dict": asdict(cfg),
                    "target_idx": target_idx,
                    "feature_cols": train_set.feature_cols,
                    "best_val_loss": best_val,
                    "epoch": epoch,
                },
                experiment.checkpoint_path,
            )
        else:
            bad_epochs += 1
            if bad_epochs >= patience:
                log(f"{experiment.name} early stopping at epoch {epoch}")
                break

    checkpoint = torch.load(experiment.checkpoint_path, map_location=device, weights_only=False)
    model.load_state_dict(checkpoint["model_state_dict"])
    train_true_events, train_pred_events = collect_real_prediction_events(
        model, train_eval_loader, device, label_len, pred_len, target_idx, train_set.scaler
    )
    val_true_events, val_pred_events = collect_real_prediction_events(
        model, val_loader, device, label_len, pred_len, target_idx, train_set.scaler
    )
    test_true_events, test_pred_events = collect_real_prediction_events(
        model, test_loader, device, label_len, pred_len, target_idx, train_set.scaler
    )
    train_event_table = forecast_event_metric_table(
        train_true_events, train_pred_events, train_set.forecast_start_times()
    )
    val_event_table = forecast_event_metric_table(
        val_true_events, val_pred_events, val_set.forecast_start_times()
    )
    test_event_table = forecast_event_metric_table(
        test_true_events, test_pred_events, test_set.forecast_start_times()
    )
    train_metrics = regression_event_metrics(train_true_events, train_pred_events, train_set.forecast_start_times())
    val_metrics = regression_event_metrics(val_true_events, val_pred_events, val_set.forecast_start_times())
    test_metrics = regression_event_metrics(test_true_events, test_pred_events, test_set.forecast_start_times())

    if event_output_dir is not None:
        os.makedirs(event_output_dir, exist_ok=True)
        event_frames = []
        month_frames = []
        for split, table in [
            ("train", train_event_table),
            ("val", val_event_table),
            ("test", test_event_table),
        ]:
            table_out = table.copy()
            table_out.insert(0, "split", split)
            table_out.insert(0, "name", experiment.name)
            event_frames.append(table_out)
            month_summary = summarize_event_metrics_by_start_month(table)
            if not month_summary.empty:
                month_summary.insert(0, "split", split)
                month_summary.insert(0, "name", experiment.name)
                month_frames.append(month_summary)
        safe_name = experiment.name.replace(os.sep, "_")
        pd.concat(event_frames, ignore_index=True).to_csv(
            os.path.join(event_output_dir, f"{safe_name}_forecast_event_metrics.csv"),
            index=False,
        )
        if month_frames:
            pd.concat(month_frames, ignore_index=True).to_csv(
                os.path.join(event_output_dir, f"{safe_name}_start_month_metrics.csv"),
                index=False,
            )

    result: dict[str, float | str | int] = {
        "name": experiment.name,
        "data_path": experiment.data_path,
        "checkpoint_path": experiment.checkpoint_path,
        "feature_count": len(train_set.feature_cols),
        "external_factor_count": len(train_set.feature_cols) - 1,
        "features": ",".join(train_set.feature_cols),
        "best_epoch": best_epoch,
        "best_val_scaled_mse": best_val,
    }
    for key, value in train_metrics.items():
        result[f"train_{key}"] = value
    for key, value in val_metrics.items():
        result[f"val_{key}"] = value
    for key, value in test_metrics.items():
        result[f"test_{key}"] = value
    return result


def write_comparison_report(results: pd.DataFrame, output_path: str) -> None:
    with open(output_path, "w", encoding="utf-8") as f:
        f.write("# 因子集合 Informer 同口径对比报告\n\n")
        f.write("## 对比对象\n\n")
        for _, row in results.iterrows():
            f.write(f"- `{row['name']}`：{row['external_factor_count']} 个外部因子，特征为 `{row['features']}`。\n")
        f.write("\n## 指标\n\n")
        metric_cols = [
            "name",
            "feature_count",
            "external_factor_count",
            "best_epoch",
            "best_val_scaled_mse",
            "train_nse",
            "train_rmse",
            "train_mae",
            "train_r",
            "train_pbias",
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
        f.write(dataframe_to_markdown_table(results[metric_cols]))
        f.write("\n")


def build_simple_factor_importance(scores_path: str, shortlist: list[str]) -> pd.DataFrame:
    """将统计初筛得分归一化为前端展示用的相对关联指数。"""
    scores = pd.read_csv(scores_path)
    selected = scores[scores["code"].isin(shortlist)].copy()
    selected = selected.set_index("code").reindex(shortlist).reset_index()
    total = float(selected["combined_score"].sum())
    selected["importance_index"] = (
        selected["combined_score"] / total * 100.0 if total > 0 else 0.0
    )
    selected["importance_rank"] = (
        selected["importance_index"].rank(method="min", ascending=False).astype("Int64")
    )
    return selected[
        ["importance_rank", "code", "combined_score", "mi_score",
         "pearson_abs", "spearman_abs", "best_lag", "importance_index"]
    ].sort_values(["importance_rank", "code"])


def write_factor_selection_reports(
    result_dir: str,
    scores_path: str,
    shortlist: list[str],
    single_results: pd.DataFrame,
    combination_results: pd.DataFrame,
    final_row: pd.Series,
) -> None:
    importance = build_simple_factor_importance(scores_path, shortlist)
    importance.to_csv(os.path.join(result_dir, "climate_factor_importance.csv"), index=False)

    final_table = pd.DataFrame([final_row.to_dict()])
    final_table.to_csv(os.path.join(result_dir, "final_informer_factor_selection.csv"), index=False)
    metric_cols = [
        "name", "external_factor_count", "features", "val_nse", "val_rmse",
        "val_mae", "val_r", "val_pbias", "test_nse", "test_rmse",
        "test_mae", "test_r", "test_pbias",
    ]
    report_path = os.path.join(result_dir, "climate_factor_importance_report.md")
    with open(report_path, "w", encoding="utf-8") as f:
        f.write("# 气候因子筛选与综合关联指数\n\n")
        f.write("## 筛选方法\n\n")
        f.write("先按训练期滞后互信息、Pearson 和 Spearman 绝对相关性进行初筛，再进行因子去冗余。去冗余后的每个候选因子直接使用 Informer 训练评价，按验证期 NSE 选出前 6～8 个因子，最后仅对这批因子进行小规模组合比较。\n\n")
        f.write("## 优选因子及综合关联指数\n\n")
        f.write("综合关联指数不是严格的神经网络贡献率，而是将已有综合关联得分在优选因子内归一化到 0～100，用于前端相对排名。\n\n")
        f.write(dataframe_to_markdown_table(importance))
        f.write("\n\n## 单因子 Informer 筛选\n\n")
        f.write(dataframe_to_markdown_table(single_results[metric_cols]))
        f.write("\n\n## 小规模组合比较\n\n")
        f.write(dataframe_to_markdown_table(combination_results[metric_cols]))
        f.write("\n\n## 最终训练组合\n\n")
        f.write(dataframe_to_markdown_table(final_table[metric_cols]))


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Use Informer directly for factor screening and small combination comparison.")
    parser.add_argument("--epochs", type=int, default=50)
    parser.add_argument("--patience", type=int, default=5)
    parser.add_argument("--batch-size", type=int, default=32)
    parser.add_argument("--lr", type=float, default=1e-4)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--shortlist-size", type=int, default=8)
    parser.add_argument("--adaptive-data-path", type=str, default=None)
    parser.add_argument("--model-dir", type=str, default=None)
    parser.add_argument("--result-dir", type=str, default=None)
    parser.add_argument("--scores-path", type=str, default=None)
    return parser.parse_args()


def add_proxy_combo_experiments(
    experiments: list[FactorExperiment],
    combo_results_path: str,
    data_path: str,
    model_dir: str,
    top_n: int,
) -> None:
    """保留旧流程的兼容接口；新的主流程不再调用该函数。"""
    if top_n <= 0 or not os.path.exists(combo_results_path):
        return
    existing = {tuple(item.feature_cols or []) for item in experiments}
    for rank, row in enumerate(pd.read_csv(combo_results_path).head(top_n).itertuples(index=False), start=1):
        factors = [factor for factor in str(row.factors).split(",") if factor]
        feature_cols = ["inflow", *factors]
        if tuple(feature_cols) in existing:
            continue
        existing.add(tuple(feature_cols))
        safe = "_".join(factors).lower()
        experiments.append(
            FactorExperiment(
                name=f"proxy_top{rank}_{safe}",
                data_path=data_path,
                checkpoint_path=os.path.join(model_dir, f"informer_proxy_top{rank}_{safe}_compare.pth"),
                feature_cols=feature_cols,
            )
        )


def main() -> None:
    args = parse_args()
    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    log(f"使用设备: {device}")
    model_dir = args.model_dir or os.path.join(_SCRIPT_DIR, "model_murong")
    result_dir = args.result_dir or os.path.join(_SCRIPT_DIR, "result_murong")
    os.makedirs(model_dir, exist_ok=True)
    os.makedirs(result_dir, exist_ok=True)

    adaptive_candidate_data_path = args.adaptive_data_path or os.path.join(
        _SCRIPT_DIR, "factor_murong", "adaptive_reduced_candidate_series_clean.csv")
    adaptive_columns = [
        column
        for column in pd.read_csv(adaptive_candidate_data_path, nrows=0).columns
        if column not in {"time", "inflow"}
    ]
    if not adaptive_columns:
        raise ValueError("去冗余候选数据中没有可用气候因子")

    def make_experiment(prefix: str, factors: list[str]) -> FactorExperiment:
        safe = "_".join(f.lower() for f in factors) if factors else "inflow"
        return FactorExperiment(
            name=f"{prefix}_{safe}",
            data_path=adaptive_candidate_data_path,
            checkpoint_path=os.path.join(model_dir, f"informer_{prefix}_{safe}.pth"),
            feature_cols=["inflow", *factors],
        )

    common_kwargs = dict(
        seq_len=12, label_len=12, pred_len=12, batch_size=args.batch_size,
        epochs=args.epochs, patience=args.patience, lr=args.lr,
        device=device, seed=args.seed,
        event_output_dir=os.path.join(result_dir, "forecast_event_metrics"),
    )

    baseline = make_experiment("baseline", [])
    baseline_result = train_one_experiment(baseline, **common_kwargs)
    single_results = []
    single_experiments = []
    for factor in adaptive_columns:
        experiment = make_experiment("single", [factor])
        single_experiments.append(experiment)
        single_results.append(train_one_experiment(experiment, **common_kwargs))
        log(f"Informer 单因子筛选完成: {factor}")

    single_df = pd.DataFrame(single_results).sort_values("val_nse", ascending=False).reset_index(drop=True)
    shortlist_size = max(6, min(8, int(args.shortlist_size)))
    shortlist = single_df["features"].str.split(",").str[-1].head(shortlist_size).tolist()
    pd.DataFrame({"rank": range(1, len(shortlist) + 1), "factor": shortlist}).to_csv(
        os.path.join(result_dir, "informer_factor_shortlist.csv"), index=False
    )
    log(f"Informer 单因子前 {len(shortlist)} 个优选因子: {', '.join(shortlist)}")

    combination_results = []
    combination_experiments = []
    for size in range(2, len(shortlist) + 1):
        experiment = make_experiment("combo", shortlist[:size])
        combination_experiments.append(experiment)
        combination_results.append(train_one_experiment(experiment, **common_kwargs))

    result_frames = [baseline_result, *single_results, *combination_results]
    result_df = pd.DataFrame(result_frames)
    best_nse = float(result_df["val_nse"].max())
    eligible = result_df[result_df["val_nse"] >= best_nse - 0.01].copy()
    eligible["factor_count"] = eligible["external_factor_count"].astype(int)
    final_row = eligible.sort_values(["factor_count", "val_nse"], ascending=[True, False]).iloc[0]
    final_name = str(final_row["name"])
    result_df["is_final_model"] = result_df["name"].eq(final_name)
    result_df.to_csv(os.path.join(result_dir, "factor_set_informer_comparison.csv"), index=False)
    write_comparison_report(result_df, os.path.join(result_dir, "factor_set_informer_comparison.md"))
    single_df.to_csv(os.path.join(result_dir, "informer_single_factor_screening.csv"), index=False)
    combo_df = pd.DataFrame(combination_results)
    combo_df.to_csv(os.path.join(result_dir, "informer_small_combination_comparison.csv"), index=False)
    scores_path = args.scores_path or os.path.join(_SCRIPT_DIR, "factor_murong", "adaptive_feature_scores.csv")
    write_factor_selection_reports(
        result_dir=result_dir,
        scores_path=scores_path,
        shortlist=shortlist,
        single_results=single_df,
        combination_results=combo_df if not combo_df.empty else single_df.head(0),
        final_row=final_row,
    )
    log(f"最终 Informer 模型: {final_name}，验证期 NSE={float(final_row['val_nse']):.6f}")
    print(result_df[["name", "external_factor_count", "val_nse", "test_nse", "is_final_model"]].to_string(index=False))


if __name__ == "__main__":
    main()
