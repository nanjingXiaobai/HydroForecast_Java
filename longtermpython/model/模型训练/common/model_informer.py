"""
Informer model for monthly inflow forecasting.

This module follows the main structure of the Informer paper:
"Informer: Beyond Efficient Transformer for Long Sequence Time-Series Forecasting".
It includes ProbSparse attention, encoder distilling, data embedding, encoder,
decoder, and the Informer wrapper.
"""

from __future__ import annotations

import math
from typing import Optional, Tuple

import torch
import torch.nn as nn
import torch.nn.functional as F


class TriangularCausalMask:
    """Causal mask used by decoder self-attention."""

    def __init__(self, batch_size: int, seq_len: int, device: torch.device) -> None:
        mask_shape = (batch_size, 1, seq_len, seq_len)
        self.mask = torch.triu(
            torch.ones(mask_shape, dtype=torch.bool, device=device),
            diagonal=1,
        )


class PositionalEmbedding(nn.Module):
    """Sinusoidal positional embedding."""

    def __init__(self, d_model: int, max_len: int = 5000) -> None:
        super().__init__()
        pe = torch.zeros(max_len, d_model).float()
        position = torch.arange(0, max_len).float().unsqueeze(1)
        div_term = torch.exp(
            torch.arange(0, d_model, 2).float() * -(math.log(10000.0) / d_model)
        )
        pe[:, 0::2] = torch.sin(position * div_term)
        pe[:, 1::2] = torch.cos(position * div_term[: pe[:, 1::2].shape[1]])
        self.register_buffer("pe", pe.unsqueeze(0), persistent=False)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        return self.pe[:, : x.size(1)]


class TokenEmbedding(nn.Module):
    """Value/token embedding implemented by Conv1d, as in common Informer code."""

    def __init__(self, c_in: int, d_model: int) -> None:
        super().__init__()
        padding = 1
        self.token_conv = nn.Conv1d(
            in_channels=c_in,
            out_channels=d_model,
            kernel_size=3,
            padding=padding,
            padding_mode="circular",
            bias=False,
        )
        nn.init.kaiming_normal_(
            self.token_conv.weight, mode="fan_in", nonlinearity="leaky_relu"
        )

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        # x: (B, L, C) -> (B, L, d_model)
        return self.token_conv(x.permute(0, 2, 1)).transpose(1, 2)


class TemporalEmbedding(nn.Module):
    """
    Temporal embedding for monthly data.

    The current dataset provides one normalized month feature:
    month_mark = (month - 1) / 11, shape (B, L, 1).
    A Linear layer is used so it remains compatible with this one-dimensional
    time feature.
    """

    def __init__(self, time_feat_dim: int, d_model: int) -> None:
        super().__init__()
        self.time_embedding = nn.Linear(time_feat_dim, d_model)

    def forward(self, x_mark: torch.Tensor) -> torch.Tensor:
        return self.time_embedding(x_mark.float())


class DataEmbedding(nn.Module):
    """Token + positional + temporal embedding."""

    def __init__(
        self,
        c_in: int,
        d_model: int,
        time_feat_dim: int = 1,
        dropout: float = 0.1,
    ) -> None:
        super().__init__()
        self.value_embedding = TokenEmbedding(c_in=c_in, d_model=d_model)
        self.position_embedding = PositionalEmbedding(d_model=d_model)
        self.temporal_embedding = TemporalEmbedding(
            time_feat_dim=time_feat_dim, d_model=d_model
        )
        self.dropout = nn.Dropout(p=dropout)

    def forward(self, x: torch.Tensor, x_mark: torch.Tensor) -> torch.Tensor:
        x = (
            self.value_embedding(x)
            + self.position_embedding(x)
            + self.temporal_embedding(x_mark)
        )
        return self.dropout(x)


class ProbAttention(nn.Module):
    """
    ProbSparse attention.

    For each query, it samples keys to estimate query sparsity, keeps the top-u
    queries, computes exact attention for them, and uses a mean/cumulative
    context for the remaining queries.
    """

    def __init__(
        self,
        mask_flag: bool = True,
        factor: int = 5,
        scale: Optional[float] = None,
        attention_dropout: float = 0.1,
        output_attention: bool = False,
    ) -> None:
        super().__init__()
        self.factor = factor
        self.scale = scale
        self.mask_flag = mask_flag
        self.output_attention = output_attention
        self.dropout = nn.Dropout(attention_dropout)

    def _prob_qk(
        self,
        q: torch.Tensor,
        k: torch.Tensor,
        sample_k: int,
        n_top: int,
    ) -> Tuple[torch.Tensor, torch.Tensor]:
        # q, k: (B, H, L, D)
        batch_size, heads, len_k, dim = k.shape
        _, _, len_q, _ = q.shape

        sample_k = min(sample_k, len_k)
        n_top = min(n_top, len_q)

        k_expand = k.unsqueeze(-3).expand(batch_size, heads, len_q, len_k, dim)
        index_sample = torch.randint(len_k, (len_q, sample_k), device=q.device)
        k_sample = k_expand[
            :,
            :,
            torch.arange(len_q, device=q.device).unsqueeze(1),
            index_sample,
            :,
        ]

        q_k_sample = torch.matmul(q.unsqueeze(-2), k_sample.transpose(-2, -1)).squeeze(
            -2
        )
        sparsity = q_k_sample.max(dim=-1)[0] - q_k_sample.mean(dim=-1)
        top_index = sparsity.topk(n_top, sorted=False)[1]

        q_reduce = q[
            torch.arange(batch_size, device=q.device)[:, None, None],
            torch.arange(heads, device=q.device)[None, :, None],
            top_index,
            :,
        ]
        q_k = torch.matmul(q_reduce, k.transpose(-2, -1))
        return q_k, top_index

    def _get_initial_context(
        self, v: torch.Tensor, len_q: int
    ) -> torch.Tensor:
        # v: (B, H, L_V, D)
        if not self.mask_flag:
            context = v.mean(dim=-2).unsqueeze(-2).expand(
                v.size(0), v.size(1), len_q, v.size(3)
            )
        else:
            # Decoder self-attention has len_q == len_v, so cumulative context
            # preserves autoregressive causality for non-selected queries.
            if len_q != v.size(2):
                context = v.mean(dim=-2).unsqueeze(-2).expand(
                    v.size(0), v.size(1), len_q, v.size(3)
                )
            else:
                context = v.cumsum(dim=-2)
        return context.clone()

    def _update_context(
        self,
        context: torch.Tensor,
        v: torch.Tensor,
        scores: torch.Tensor,
        index: torch.Tensor,
        len_q: int,
        attn_mask: Optional[torch.Tensor],
    ) -> Tuple[torch.Tensor, Optional[torch.Tensor]]:
        batch_size, heads, len_v, _ = v.shape

        if self.mask_flag:
            # scores 只包含 ProbSparse 选中的 top-u queries，形状为
            # (B, H, n_top, L_K)。这里直接根据被选中 query 的真实时间位置
            # 构造因果掩码：key 的时间位置不能大于 query 的时间位置。
            key_positions = torch.arange(len_v, device=v.device).view(1, 1, 1, len_v)
            query_positions = index.unsqueeze(-1)
            prob_mask = key_positions > query_positions
            scores = scores.masked_fill(prob_mask, -torch.inf)

        attn = torch.softmax(scores, dim=-1)
        context[
            torch.arange(batch_size, device=v.device)[:, None, None],
            torch.arange(heads, device=v.device)[None, :, None],
            index,
            :,
        ] = torch.matmul(self.dropout(attn), v)

        if self.output_attention:
            full_attn = torch.zeros(
                batch_size, heads, len_q, len_v, device=v.device, dtype=attn.dtype
            )
            full_attn[
                torch.arange(batch_size, device=v.device)[:, None, None],
                torch.arange(heads, device=v.device)[None, :, None],
                index,
                :,
            ] = attn
            return context, full_attn
        return context, None

    def forward(
        self,
        queries: torch.Tensor,
        keys: torch.Tensor,
        values: torch.Tensor,
        attn_mask: Optional[torch.Tensor],
    ) -> Tuple[torch.Tensor, Optional[torch.Tensor]]:
        # Input: (B, L, H, D)
        batch_size, len_q, heads, dim = queries.shape
        _, len_k, _, _ = keys.shape

        q = queries.transpose(1, 2)
        k = keys.transpose(1, 2)
        v = values.transpose(1, 2)

        sample_k = self.factor * math.ceil(math.log(len_k + 1))
        n_top = self.factor * math.ceil(math.log(len_q + 1))

        scores_top, index = self._prob_qk(q, k, sample_k=sample_k, n_top=n_top)
        scale = self.scale or 1.0 / math.sqrt(dim)
        scores_top = scores_top * scale

        context = self._get_initial_context(v, len_q)
        context, attn = self._update_context(
            context, v, scores_top, index, len_q, attn_mask
        )
        return context.transpose(1, 2).contiguous(), attn


class FullAttention(nn.Module):
    """Full scaled dot-product attention used for decoder cross-attention."""

    def __init__(
        self,
        mask_flag: bool = False,
        scale: Optional[float] = None,
        attention_dropout: float = 0.1,
        output_attention: bool = False,
    ) -> None:
        super().__init__()
        self.scale = scale
        self.mask_flag = mask_flag
        self.output_attention = output_attention
        self.dropout = nn.Dropout(attention_dropout)

    def forward(
        self,
        queries: torch.Tensor,
        keys: torch.Tensor,
        values: torch.Tensor,
        attn_mask: Optional[torch.Tensor],
    ) -> Tuple[torch.Tensor, Optional[torch.Tensor]]:
        batch_size, len_q, heads, dim = queries.shape
        _, len_k, _, _ = keys.shape
        scale = self.scale or 1.0 / math.sqrt(dim)

        scores = torch.einsum("blhe,bshe->bhls", queries, keys) * scale
        if self.mask_flag:
            if attn_mask is None:
                attn_mask = TriangularCausalMask(batch_size, len_q, queries.device).mask
            scores = scores.masked_fill(attn_mask, -torch.inf)

        attn = self.dropout(torch.softmax(scores, dim=-1))
        out = torch.einsum("bhls,bshd->blhd", attn, values).contiguous()
        return out, attn if self.output_attention else None


class AttentionLayer(nn.Module):
    """Multi-head projection wrapper around attention."""

    def __init__(
        self,
        attention: nn.Module,
        d_model: int,
        n_heads: int,
        d_keys: Optional[int] = None,
        d_values: Optional[int] = None,
    ) -> None:
        super().__init__()
        d_keys = d_keys or (d_model // n_heads)
        d_values = d_values or (d_model // n_heads)

        self.inner_attention = attention
        self.query_projection = nn.Linear(d_model, d_keys * n_heads)
        self.key_projection = nn.Linear(d_model, d_keys * n_heads)
        self.value_projection = nn.Linear(d_model, d_values * n_heads)
        self.out_projection = nn.Linear(d_values * n_heads, d_model)
        self.n_heads = n_heads

    def forward(
        self,
        queries: torch.Tensor,
        keys: torch.Tensor,
        values: torch.Tensor,
        attn_mask: Optional[torch.Tensor] = None,
    ) -> Tuple[torch.Tensor, Optional[torch.Tensor]]:
        batch_size, len_q, _ = queries.shape
        _, len_k, _ = keys.shape
        heads = self.n_heads

        q = self.query_projection(queries).view(batch_size, len_q, heads, -1)
        k = self.key_projection(keys).view(batch_size, len_k, heads, -1)
        v = self.value_projection(values).view(batch_size, len_k, heads, -1)

        out, attn = self.inner_attention(q, k, v, attn_mask)
        out = out.view(batch_size, len_q, -1)
        return self.out_projection(out), attn


class ConvLayer(nn.Module):
    """Informer encoder distilling layer: Conv1d + BatchNorm + ELU + MaxPool."""

    def __init__(self, c_in: int) -> None:
        super().__init__()
        self.down_conv = nn.Conv1d(
            in_channels=c_in,
            out_channels=c_in,
            kernel_size=3,
            padding=1,
            padding_mode="circular",
        )
        self.norm = nn.BatchNorm1d(c_in)
        self.activation = nn.ELU()
        self.max_pool = nn.MaxPool1d(kernel_size=3, stride=2, padding=1)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        # x: (B, L, D)
        x = self.down_conv(x.permute(0, 2, 1))
        x = self.norm(x)
        x = self.activation(x)
        x = self.max_pool(x)
        return x.transpose(1, 2)


class EncoderLayer(nn.Module):
    def __init__(
        self,
        attention: AttentionLayer,
        d_model: int,
        d_ff: int = 256,
        dropout: float = 0.1,
        activation: str = "gelu",
    ) -> None:
        super().__init__()
        d_ff = d_ff or 4 * d_model
        self.attention = attention
        self.conv1 = nn.Conv1d(in_channels=d_model, out_channels=d_ff, kernel_size=1)
        self.conv2 = nn.Conv1d(in_channels=d_ff, out_channels=d_model, kernel_size=1)
        self.norm1 = nn.LayerNorm(d_model)
        self.norm2 = nn.LayerNorm(d_model)
        self.dropout = nn.Dropout(dropout)
        self.activation = F.gelu if activation == "gelu" else F.relu

    def forward(
        self, x: torch.Tensor, attn_mask: Optional[torch.Tensor] = None
    ) -> Tuple[torch.Tensor, Optional[torch.Tensor]]:
        new_x, attn = self.attention(x, x, x, attn_mask=attn_mask)
        x = x + self.dropout(new_x)

        y = self.norm1(x)
        y = self.dropout(self.activation(self.conv1(y.transpose(1, 2))))
        y = self.dropout(self.conv2(y).transpose(1, 2))
        return self.norm2(x + y), attn


class Encoder(nn.Module):
    def __init__(
        self,
        attn_layers: list[EncoderLayer],
        conv_layers: Optional[list[ConvLayer]] = None,
        norm_layer: Optional[nn.Module] = None,
    ) -> None:
        super().__init__()
        self.attn_layers = nn.ModuleList(attn_layers)
        self.conv_layers = nn.ModuleList(conv_layers) if conv_layers is not None else None
        self.norm = norm_layer

    def forward(
        self, x: torch.Tensor, attn_mask: Optional[torch.Tensor] = None
    ) -> Tuple[torch.Tensor, list[Optional[torch.Tensor]]]:
        attns: list[Optional[torch.Tensor]] = []
        if self.conv_layers is not None:
            for attn_layer, conv_layer in zip(self.attn_layers[:-1], self.conv_layers):
                x, attn = attn_layer(x, attn_mask=attn_mask)
                x = conv_layer(x)
                attns.append(attn)
            x, attn = self.attn_layers[-1](x, attn_mask=attn_mask)
            attns.append(attn)
        else:
            for attn_layer in self.attn_layers:
                x, attn = attn_layer(x, attn_mask=attn_mask)
                attns.append(attn)

        if self.norm is not None:
            x = self.norm(x)
        return x, attns


class DecoderLayer(nn.Module):
    def __init__(
        self,
        self_attention: AttentionLayer,
        cross_attention: AttentionLayer,
        d_model: int,
        d_ff: int = 256,
        dropout: float = 0.1,
        activation: str = "gelu",
    ) -> None:
        super().__init__()
        d_ff = d_ff or 4 * d_model
        self.self_attention = self_attention
        self.cross_attention = cross_attention
        self.conv1 = nn.Conv1d(in_channels=d_model, out_channels=d_ff, kernel_size=1)
        self.conv2 = nn.Conv1d(in_channels=d_ff, out_channels=d_model, kernel_size=1)
        self.norm1 = nn.LayerNorm(d_model)
        self.norm2 = nn.LayerNorm(d_model)
        self.norm3 = nn.LayerNorm(d_model)
        self.dropout = nn.Dropout(dropout)
        self.activation = F.gelu if activation == "gelu" else F.relu

    def forward(
        self,
        x: torch.Tensor,
        cross: torch.Tensor,
        x_mask: Optional[torch.Tensor] = None,
        cross_mask: Optional[torch.Tensor] = None,
    ) -> torch.Tensor:
        x = x + self.dropout(
            self.self_attention(x, x, x, attn_mask=x_mask)[0]
        )
        x = self.norm1(x)

        x = x + self.dropout(
            self.cross_attention(x, cross, cross, attn_mask=cross_mask)[0]
        )
        y = self.norm2(x)
        y = self.dropout(self.activation(self.conv1(y.transpose(1, 2))))
        y = self.dropout(self.conv2(y).transpose(1, 2))
        return self.norm3(x + y)


class Decoder(nn.Module):
    def __init__(
        self,
        layers: list[DecoderLayer],
        norm_layer: Optional[nn.Module] = None,
        projection: Optional[nn.Module] = None,
    ) -> None:
        super().__init__()
        self.layers = nn.ModuleList(layers)
        self.norm = norm_layer
        self.projection = projection

    def forward(
        self,
        x: torch.Tensor,
        cross: torch.Tensor,
        x_mask: Optional[torch.Tensor] = None,
        cross_mask: Optional[torch.Tensor] = None,
    ) -> torch.Tensor:
        for layer in self.layers:
            x = layer(x, cross, x_mask=x_mask, cross_mask=cross_mask)

        if self.norm is not None:
            x = self.norm(x)
        if self.projection is not None:
            x = self.projection(x)
        return x


class Informer(nn.Module):
    """
    Informer for MS forecasting.

    Forward signature is compatible with the existing training loop:
    model(x_enc, x_mark_enc, x_dec, x_mark_dec) -> (B, label_len+pred_len, c_out)
    """

    def __init__(
        self,
        enc_in: int,
        dec_in: int,
        c_out: int,
        seq_len: int,
        label_len: int,
        pred_len: int,
        factor: int = 5,
        d_model: int = 128,
        n_heads: int = 8,
        e_layers: int = 2,
        d_layers: int = 1,
        d_ff: int = 256,
        dropout: float = 0.1,
        attn: str = "prob",
        activation: str = "gelu",
        output_attention: bool = False,
        distil: bool = True,
        time_feat_dim: int = 1,
    ) -> None:
        super().__init__()
        self.pred_len = pred_len
        self.label_len = label_len
        self.output_attention = output_attention

        attn_cls = ProbAttention if attn == "prob" else FullAttention

        self.enc_embedding = DataEmbedding(
            enc_in, d_model, time_feat_dim=time_feat_dim, dropout=dropout
        )
        self.dec_embedding = DataEmbedding(
            dec_in, d_model, time_feat_dim=time_feat_dim, dropout=dropout
        )

        self.encoder = Encoder(
            [
                EncoderLayer(
                    AttentionLayer(
                        attn_cls(
                            mask_flag=False,
                            factor=factor,
                            attention_dropout=dropout,
                            output_attention=output_attention,
                        )
                        if attn == "prob"
                        else attn_cls(
                            mask_flag=False,
                            attention_dropout=dropout,
                            output_attention=output_attention,
                        ),
                        d_model,
                        n_heads,
                    ),
                    d_model,
                    d_ff=d_ff,
                    dropout=dropout,
                    activation=activation,
                )
                for _ in range(e_layers)
            ],
            [
                ConvLayer(d_model)
                for _ in range(e_layers - 1)
            ]
            if distil and e_layers > 1
            else None,
            norm_layer=nn.LayerNorm(d_model),
        )

        self.decoder = Decoder(
            [
                DecoderLayer(
                    AttentionLayer(
                        ProbAttention(
                            mask_flag=True,
                            factor=factor,
                            attention_dropout=dropout,
                            output_attention=False,
                        ),
                        d_model,
                        n_heads,
                    ),
                    AttentionLayer(
                        FullAttention(
                            mask_flag=False,
                            attention_dropout=dropout,
                            output_attention=False,
                        ),
                        d_model,
                        n_heads,
                    ),
                    d_model,
                    d_ff=d_ff,
                    dropout=dropout,
                    activation=activation,
                )
                for _ in range(d_layers)
            ],
            norm_layer=nn.LayerNorm(d_model),
            projection=nn.Linear(d_model, c_out, bias=True),
        )

    def forward(
        self,
        x_enc: torch.Tensor,
        x_mark_enc: torch.Tensor,
        x_dec: torch.Tensor,
        x_mark_dec: torch.Tensor,
        enc_self_mask: Optional[torch.Tensor] = None,
        dec_self_mask: Optional[torch.Tensor] = None,
        dec_enc_mask: Optional[torch.Tensor] = None,
    ) -> torch.Tensor | Tuple[torch.Tensor, list[Optional[torch.Tensor]]]:
        enc_out = self.enc_embedding(x_enc, x_mark_enc)
        enc_out, attns = self.encoder(enc_out, attn_mask=enc_self_mask)

        dec_out = self.dec_embedding(x_dec, x_mark_dec)
        dec_out = self.decoder(
            dec_out, enc_out, x_mask=dec_self_mask, cross_mask=dec_enc_mask
        )

        if self.output_attention:
            return dec_out, attns
        return dec_out
