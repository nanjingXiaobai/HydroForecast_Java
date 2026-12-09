from dataclasses import dataclass
import torch
from .model_informer import Informer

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
