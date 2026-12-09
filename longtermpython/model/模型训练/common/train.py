"""
月度径流 MS 任务训练脚本：Informer 模型。

本脚本保留原有的数据加载、MS 单变量监督、Decoder 输入构造、
验证集评估、Early Stopping 和 best_model.pth 保存机制。

重要说明：
- 旧版 best_model.pth 是 Transformer_Baseline 的权重，不能直接用于 Informer。
- 修改为 Informer 后，需要重新运行本脚本训练新的 best_model.pth。
"""

from __future__ import annotations

import os
import sys
from dataclasses import asdict, dataclass
from typing import Any

import torch
import torch.nn as nn
from torch.utils.data import DataLoader

# 保证可从同目录导入数据集和模型
_SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if _SCRIPT_DIR not in sys.path:
    sys.path.insert(0, _SCRIPT_DIR)

from model_informer import Informer


@dataclass
class InformerConfig:
    """Informer 训练与模型配置。"""

    enc_in: int = 21
    dec_in: int = 21
    c_out: int = 1
    seq_len: int = 12
    label_len: int = 12
    pred_len: int = 12
    factor: int = 5
    d_model: int = 128
    n_heads: int = 8
    e_layers: int = 2
    d_layers: int = 1
    d_ff: int = 256
    dropout: float = 0.1
    attn: str = "prob"
    activation: str = "gelu"
    output_attention: bool = False
    distil: bool = True
    time_feat_dim: int = 1


def build_model(cfg: InformerConfig) -> Informer:
    """根据配置实例化 Informer，供训练、预测脚本复用。"""
    return Informer(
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


def build_dec_inp(batch_y: torch.Tensor, label_len: int, pred_len: int) -> torch.Tensor:
    """
    构造 Informer Decoder 输入 dec_inp。

    batch_y 形状为 (B, label_len + pred_len, C)，其中：
    - 前 label_len 步是预测起点之前的真实历史启动段，可以作为 Decoder 条件输入；
    - 后 pred_len 步对应未来待预测月份，训练时必须填 0，不能把未来真实值喂给模型，
      否则就会发生数据泄露。

    最终 dec_inp 形状仍为 (B, label_len + pred_len, C)。
    """
    true_part = batch_y[:, :label_len, :]
    zero_part = torch.zeros_like(batch_y[:, -pred_len:, :])
    return torch.cat([true_part, zero_part], dim=1)


def get_target_feature_index(dataset: Any, target_name: str) -> int:
    """在 21 维特征中找到 inflow 对应的列索引，避免写死为 0 或 -1。"""
    if target_name not in dataset.feature_cols:
        raise KeyError(f"目标列 '{target_name}' 不在 feature_cols 中: {dataset.feature_cols}")
    return dataset.feature_cols.index(target_name)


def train_one_epoch(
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
    total_loss = 0.0
    n_batches = 0

    for batch_x, batch_y, batch_x_mark, batch_y_mark in loader:
        batch_x = batch_x.to(device)
        batch_y = batch_y.to(device)
        batch_x_mark = batch_x_mark.to(device)
        batch_y_mark = batch_y_mark.to(device)

        # Informer Decoder 输入：前 12 个月真实启动段 + 后 12 个月全 0 占位。
        # 后 12 个月不能使用真实未来值，避免训练时信息泄露。
        dec_inp = build_dec_inp(batch_y, label_len, pred_len)

        optimizer.zero_grad(set_to_none=True)
        outputs = model(batch_x, batch_x_mark, dec_inp, batch_y_mark)

        # MS 任务：模型输入是 21 维，输出只监督 inflow 这一维。
        # 只对最后 pred_len=12 个未来月份计算 MSE。
        pred_slice = outputs[:, -pred_len:, 0]
        true_slice = batch_y[:, label_len : label_len + pred_len, target_idx]
        loss = criterion(pred_slice, true_slice)

        loss.backward()
        optimizer.step()

        total_loss += loss.item()
        n_batches += 1

    return total_loss / max(n_batches, 1)


@torch.no_grad()
def evaluate(
    model: nn.Module,
    loader: DataLoader,
    criterion: nn.Module,
    device: torch.device,
    label_len: int,
    pred_len: int,
    target_idx: int,
) -> float:
    model.eval()
    total_loss = 0.0
    n_batches = 0

    for batch_x, batch_y, batch_x_mark, batch_y_mark in loader:
        batch_x = batch_x.to(device)
        batch_y = batch_y.to(device)
        batch_x_mark = batch_x_mark.to(device)
        batch_y_mark = batch_y_mark.to(device)

        dec_inp = build_dec_inp(batch_y, label_len, pred_len)
        outputs = model(batch_x, batch_x_mark, dec_inp, batch_y_mark)

        pred_slice = outputs[:, -pred_len:, 0]
        true_slice = batch_y[:, label_len : label_len + pred_len, target_idx]
        loss = criterion(pred_slice, true_slice)

        total_loss += loss.item()
        n_batches += 1

    return total_loss / max(n_batches, 1)


@torch.no_grad()
def quick_forward_check(
    model: nn.Module,
    loader: DataLoader,
    device: torch.device,
    label_len: int,
    pred_len: int,
) -> None:
    """训练前做一次前向传播检查，确认 Informer 输出形状正确。"""
    model.eval()
    batch_x, batch_y, batch_x_mark, batch_y_mark = next(iter(loader))
    batch_x = batch_x.to(device)
    batch_y = batch_y.to(device)
    batch_x_mark = batch_x_mark.to(device)
    batch_y_mark = batch_y_mark.to(device)
    dec_inp = build_dec_inp(batch_y, label_len, pred_len)
    outputs = model(batch_x, batch_x_mark, dec_inp, batch_y_mark)
    expected = (batch_x.size(0), label_len + pred_len, 1)
    if tuple(outputs.shape) != expected:
        raise RuntimeError(f"Informer 输出形状异常: {tuple(outputs.shape)}，期望: {expected}")
    print(f"前向传播检查通过，outputs.shape = {tuple(outputs.shape)}")


