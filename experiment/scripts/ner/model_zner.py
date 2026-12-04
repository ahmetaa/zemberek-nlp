"""
Bit-exact PyTorch implementation and ZNER v1 binary exporter for Zemberek's
pure-Java IDCNN-CRF Named Entity Recognition model (`IdcnnCrfNerModel.java`).

Architecture:
  1. Token representation:
     [LemmaEmb ; WordEmb ; CharCNN(original-case, k=2,3,4) ; ShapeEmb(12) ;
      PosEmb ; SecPosEmb ; CaseEmb ; LexHintEmb(16)]
  2. Input projection: h0 = ReLU(LayerNorm(Linear(x)))
  3. Stacked Dilated 1D Residual Conv blocks (k=3, e.g. dilations=[1,2,4,1,2,4]):
     h_{l+1} = LayerNorm(h_l + ReLU(Conv1d_dilated(h_l)))
  4. Linear emission head + exact Linear-Chain BIOES/BIO CRF.
"""

from __future__ import annotations

import gzip
import json
import math
import struct
from dataclasses import dataclass, field
from pathlib import Path
from typing import Dict, Iterable, List, Optional, Sequence, Tuple

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F

ZNER_MAGIC = 0x5A4E4552  # "ZNER"
ZNER_VERSION = 1
DTYPE_FP32 = 0
DTYPE_INT8 = 1
CHAR_KERNELS = (2, 3, 4)
NUM_SHAPES = 12
NUM_LEX_HINTS = 16


@dataclass
class ZnerConfig:
    lemma_dim: int = 96
    word_dim: int = 64
    char_dim: int = 32
    char_filters: int = 32
    max_char_len: int = 24
    shape_dim: int = 16
    pos_dim: int = 16
    sec_pos_dim: int = 12
    case_dim: int = 12
    lex_hint_dim: int = 12
    hidden_dim: int = 224
    dilations: List[int] = field(default_factory=lambda: [1, 2, 4, 1, 2, 4])
    dropout: float = 0.25

    @property
    def input_dim(self) -> int:
        return (
            self.lemma_dim
            + self.word_dim
            + len(CHAR_KERNELS) * self.char_filters
            + self.shape_dim
            + self.pos_dim
            + self.sec_pos_dim
            + self.case_dim
            + self.lex_hint_dim
        )


PRESETS: Dict[str, ZnerConfig] = {
    "compact": ZnerConfig(
        lemma_dim=64,
        word_dim=48,
        char_dim=24,
        char_filters=24,
        max_char_len=24,
        shape_dim=12,
        pos_dim=12,
        sec_pos_dim=8,
        case_dim=8,
        lex_hint_dim=8,
        hidden_dim=160,
        dilations=[1, 2, 4, 1, 2, 4],
        dropout=0.25,
    ),
    "medium": ZnerConfig(
        lemma_dim=96,
        word_dim=64,
        char_dim=32,
        char_filters=32,
        max_char_len=24,
        shape_dim=16,
        pos_dim=16,
        sec_pos_dim=12,
        case_dim=12,
        lex_hint_dim=12,
        hidden_dim=224,
        dilations=[1, 2, 4, 1, 2, 4],
        dropout=0.30,
    ),
    "large": ZnerConfig(
        lemma_dim=128,
        word_dim=96,
        char_dim=32,
        char_filters=48,
        max_char_len=24,
        shape_dim=16,
        pos_dim=16,
        sec_pos_dim=12,
        case_dim=12,
        lex_hint_dim=12,
        hidden_dim=288,
        dilations=[1, 2, 4, 1, 2, 4],
        dropout=0.33,
    ),
}


@dataclass
class ZnerVocabs:
    lemma: List[str]
    word: List[str]
    char: List[str]
    pos: List[str]
    sec_pos: List[str]
    case_tag: List[str]
    tags: List[str]

    def __post_init__(self) -> None:
        self.lemma2id = {s: i for i, s in enumerate(self.lemma)}
        self.word2id = {s: i for i, s in enumerate(self.word)}
        self.char2id = {s: i for i, s in enumerate(self.char) if i >= 2}
        self.pos2id = {s: i for i, s in enumerate(self.pos)}
        self.sec_pos2id = {s: i for i, s in enumerate(self.sec_pos)}
        self.case2id = {s: i for i, s in enumerate(self.case_tag)}
        self.tag2id = {s: i for i, s in enumerate(self.tags)}


def build_vocabs(
    records: Sequence[dict],
    max_lemma: int = 32000,
    max_word: int = 32000,
    min_freq: int = 2,
    max_chars: int = 256,
) -> ZnerVocabs:
    from collections import Counter

    lemma_c: Counter[str] = Counter()
    word_c: Counter[str] = Counter()
    char_c: Counter[str] = Counter()
    pos_s = set()
    sec_pos_s = set()
    case_s = set()
    tag_s = set()

    for r in records:
        lemma_c.update(r["lemma_lower"])
        word_c.update(r["word_lower"])
        for tok in r["tokens"]:
            char_c.update(tok)
        pos_s.update(r["pos"])
        sec_pos_s.update(r["sec_pos"])
        case_s.update(r["case_tag"])
        if "tags" in r and r["tags"] is not None:
            tag_s.update(r["tags"])

    lemma_v = ["<PAD>", "<UNK>"] + [
        w for w, c in lemma_c.most_common(max_lemma - 2) if c >= min_freq
    ]
    word_v = ["<PAD>", "<UNK>"] + [
        w for w, c in word_c.most_common(max_word - 2) if c >= min_freq
    ]
    char_v = ["<PAD>", "<UNK>"] + [
        ch for ch, _ in char_c.most_common(max_chars - 2)
        if len(ch) == 1 and ord(ch) <= 0xFFFF
    ]
    pos_v = ["<UNK>"] + sorted(pos_s)
    sec_pos_v = ["<UNK>"] + sorted(sec_pos_s)
    case_v = ["<UNK>"] + sorted(case_s)

    # Ensure "O" is always tag 0, then sorted BIOES/BIO tags
    tag_s.discard("O")
    tag_v = ["O"] + sorted(tag_s)

    return ZnerVocabs(
        lemma=lemma_v,
        word=word_v,
        char=char_v,
        pos=pos_v,
        sec_pos=sec_pos_v,
        case_tag=case_v,
        tags=tag_v,
    )


def _parse_tag(tag: str) -> Tuple[str, str]:
    if not tag or tag == "O" or len(tag) < 3 or tag[1] != "-":
        return ("O", "")
    p = tag[0].upper()
    if p == "U":
        p = "S"
    elif p == "L":
        p = "E"
    return (p, tag[2:])


def build_bioes_masks(tag_vocab: Sequence[str]) -> Tuple[np.ndarray, np.ndarray, np.ndarray]:
    """Builds exact start, end, and transition validity masks matching BioesViterbiCrf.java."""
    k = len(tag_vocab)
    parsed = [_parse_tag(t) for t in tag_vocab]
    bioes_mode = any(p in ("E", "S") for p, _ in parsed)

    valid_start = np.zeros(k, dtype=bool)
    valid_end = np.zeros(k, dtype=bool)
    valid_trans = np.zeros((k, k), dtype=bool)

    for i, (p1, t1) in enumerate(parsed):
        if bioes_mode:
            valid_start[i] = p1 in ("O", "B", "S")
            valid_end[i] = p1 in ("O", "E", "S")
        else:
            valid_start[i] = p1 in ("O", "B")
            valid_end[i] = True

        for j, (p2, t2) in enumerate(parsed):
            if bioes_mode:
                if p1 in ("O", "E", "S"):
                    valid_trans[i, j] = p2 in ("O", "B", "S")
                elif p1 in ("B", "I"):
                    valid_trans[i, j] = (p2 in ("I", "E")) and (t1 == t2)
            else:
                if p1 == "O":
                    valid_trans[i, j] = p2 in ("O", "B")
                elif p1 in ("B", "I"):
                    valid_trans[i, j] = (p2 in ("O", "B")) or (p2 == "I" and t1 == t2)

    return valid_start, valid_end, valid_trans


class LinearChainCrf(nn.Module):
    """Exact linear-chain CRF with vectorized log-partition NLL and BIOES-constrained Viterbi."""

    def __init__(self, tag_vocab: Sequence[str]) -> None:
        super().__init__()
        self.tag_vocab = list(tag_vocab)
        self.num_tags = len(tag_vocab)
        self.transitions = nn.Parameter(torch.empty(self.num_tags, self.num_tags))
        self.start_transitions = nn.Parameter(torch.empty(self.num_tags))
        self.end_transitions = nn.Parameter(torch.empty(self.num_tags))
        nn.init.uniform_(self.transitions, -0.1, 0.1)
        nn.init.uniform_(self.start_transitions, -0.1, 0.1)
        nn.init.uniform_(self.end_transitions, -0.1, 0.1)

        vs, ve, vt = build_bioes_masks(tag_vocab)
        self.register_buffer("valid_start", torch.tensor(vs, dtype=torch.bool))
        self.register_buffer("valid_end", torch.tensor(ve, dtype=torch.bool))
        self.register_buffer("valid_trans", torch.tensor(vt, dtype=torch.bool))

    def _masked_params(self) -> Tuple[torch.Tensor, torch.Tensor, torch.Tensor]:
        neg_inf = -1e4
        start = torch.where(self.valid_start, self.start_transitions, torch.full_like(self.start_transitions, neg_inf))
        end = torch.where(self.valid_end, self.end_transitions, torch.full_like(self.end_transitions, neg_inf))
        trans = torch.where(self.valid_trans, self.transitions, torch.full_like(self.transitions, neg_inf))
        return start, end, trans

    def neg_log_likelihood(
        self,
        emissions: torch.Tensor,
        tags: torch.Tensor,
        mask: torch.Tensor,
        sample_weights: Optional[torch.Tensor] = None,
    ) -> torch.Tensor:
        """
        emissions: [B, T, K]
        tags:      [B, T] (long)
        mask:      [B, T] (bool, True for valid tokens)
        """
        start, end, trans = self._masked_params()
        B, T, K = emissions.shape

        # Forward algorithm for log Z(x)
        alpha = start.unsqueeze(0) + emissions[:, 0]  # [B, K]
        for t in range(1, T):
            # alpha[:, :, None] + trans[None, :, :] + emissions[:, t, None, :]
            scores = alpha.unsqueeze(2) + trans.unsqueeze(0) + emissions[:, t].unsqueeze(1)
            next_alpha = torch.logsumexp(scores, dim=1)  # [B, K]
            m = mask[:, t].unsqueeze(1)
            alpha = torch.where(m, next_alpha, alpha)
        log_z = torch.logsumexp(alpha + end.unsqueeze(0), dim=1)  # [B]

        # Gold path score
        gold = start[tags[:, 0]] + emissions[:, 0].gather(1, tags[:, 0].unsqueeze(1)).squeeze(1)
        for t in range(1, T):
            m = mask[:, t].float()
            step_emit = emissions[:, t].gather(1, tags[:, t].unsqueeze(1)).squeeze(1)
            step_trans = trans[tags[:, t - 1], tags[:, t]]
            gold = gold + (step_emit + step_trans) * m
        last_idx = mask.long().sum(dim=1) - 1
        last_tags = tags.gather(1, last_idx.unsqueeze(1)).squeeze(1)
        gold = gold + end[last_tags]

        nll = log_z - gold  # [B]
        # Normalize per token for stable gradient scale across sentence lengths
        lengths = mask.float().sum(dim=1).clamp(min=1.0)
        nll = nll / lengths
        if sample_weights is not None:
            return (nll * sample_weights).sum() / sample_weights.sum().clamp(min=1e-6)
        return nll.mean()

    @torch.no_grad()
    def decode(self, emissions: torch.Tensor, mask: torch.Tensor) -> List[List[int]]:
        """Exact BIOES/BIO Viterbi decoding matching BioesViterbiCrf.java."""
        B, T, K = emissions.shape
        neg_inf = float("-inf")
        start = torch.where(
            self.valid_start, self.start_transitions, torch.full_like(self.start_transitions, neg_inf)
        )
        end = torch.where(
            self.valid_end, self.end_transitions, torch.full_like(self.end_transitions, neg_inf)
        )
        trans = torch.where(
            self.valid_trans, self.transitions, torch.full_like(self.transitions, neg_inf)
        )

        em_np = emissions.detach().cpu().numpy()
        mask_np = mask.detach().cpu().numpy()
        start_np = start.detach().cpu().numpy()
        end_np = end.detach().cpu().numpy()
        trans_np = trans.detach().cpu().numpy()

        results: List[List[int]] = []
        for b in range(B):
            seq_len = int(mask_np[b].sum())
            if seq_len == 0:
                results.append([])
                continue
            dp = start_np + em_np[b, 0]
            backptr = np.zeros((seq_len, K), dtype=np.int64)
            for t in range(1, seq_len):
                cand = dp[:, None] + trans_np  # [K, K]
                best_prev = np.argmax(cand, axis=0)
                dp = cand[best_prev, np.arange(K)] + em_np[b, t]
                backptr[t] = best_prev
            final_scores = dp + end_np
            best_last = int(np.argmax(final_scores))
            path = [0] * seq_len
            curr = best_last
            for t in range(seq_len - 1, -1, -1):
                path[t] = curr
                curr = int(backptr[t, curr])
            results.append(path)
        return results


class DilatedResidualBlock(nn.Module):
    """y = LayerNorm(x + ReLU(Conv1d(x, k=3, dilation=d, padding=d)))."""

    def __init__(self, hidden_dim: int, dilation: int, dropout: float) -> None:
        super().__init__()
        self.dilation = dilation
        self.conv = nn.Conv1d(
            hidden_dim, hidden_dim, kernel_size=3, padding=dilation, dilation=dilation
        )
        self.ln = nn.LayerNorm(hidden_dim, eps=1e-5)
        self.dropout = nn.Dropout(dropout)

    def forward(self, x: torch.Tensor, mask: torch.Tensor) -> torch.Tensor:
        # x: [B, T, D], mask: [B, T] (bool)
        # Zero padded positions BEFORE conv so dilated taps outside sentence are exact zeros!
        x_masked = x * mask.unsqueeze(-1).float()
        c = self.conv(x_masked.transpose(1, 2)).transpose(1, 2)
        c = F.relu(c)
        c = self.dropout(c)
        out = self.ln(x_masked + c)
        return out * mask.unsqueeze(-1).float()


class ZnerIdcnnCrf(nn.Module):
    """Bit-exact PyTorch counterpart to `zemberek.ner.IdcnnCrfNerModel`."""

    def __init__(self, config: ZnerConfig, vocabs: ZnerVocabs) -> None:
        super().__init__()
        self.config = config
        self.vocabs = vocabs

        self.lemma_emb = nn.Embedding(len(vocabs.lemma), config.lemma_dim, padding_idx=0)
        self.word_emb = nn.Embedding(len(vocabs.word), config.word_dim, padding_idx=0)
        self.char_emb = nn.Embedding(len(vocabs.char), config.char_dim, padding_idx=0)
        self.shape_emb = nn.Embedding(NUM_SHAPES, config.shape_dim)
        self.pos_emb = nn.Embedding(len(vocabs.pos), config.pos_dim)
        self.sec_pos_emb = nn.Embedding(len(vocabs.sec_pos), config.sec_pos_dim)
        self.case_emb = nn.Embedding(len(vocabs.case_tag), config.case_dim)
        self.lex_hint_emb = nn.Embedding(NUM_LEX_HINTS, config.lex_hint_dim)

        self.char_convs = nn.ModuleList(
            [nn.Conv1d(config.char_dim, config.char_filters, kernel_size=k) for k in CHAR_KERNELS]
        )

        self.feat_dropout = nn.Dropout(config.dropout)
        self.in_proj = nn.Linear(config.input_dim, config.hidden_dim)
        self.in_ln = nn.LayerNorm(config.hidden_dim, eps=1e-5)

        self.blocks = nn.ModuleList(
            [DilatedResidualBlock(config.hidden_dim, d, config.dropout) for d in config.dilations]
        )
        self.out_dropout = nn.Dropout(config.dropout)
        self.emit = nn.Linear(config.hidden_dim, len(vocabs.tags))
        self.crf = LinearChainCrf(vocabs.tags)

    def _compute_char_cnn(self, char_ids: torch.Tensor, char_lens: torch.Tensor) -> torch.Tensor:
        """
        Matches IdcnnCrfNerModel.computeCharCnn bit-for-bit:
          - char_ids: [N, L_max] (padded with 0 = <PAD>)
          - char_lens: [N] (actual clamped token lengths)
        """
        N, L = char_ids.shape
        device = char_ids.device
        ce = self.char_emb(char_ids).transpose(1, 2)  # [N, C_dim, L]
        pooled = []
        pos_idx = torch.arange(L, device=device)

        for k, conv in zip(CHAR_KERNELS, self.char_convs):
            # L is guaranteed >= max(CHAR_KERNELS) by collate
            c = F.relu(conv(ce))  # [N, F, L - k + 1]
            num_win = c.shape[2]
            eff_len = torch.clamp(char_lens, min=k)  # [N]
            valid_win = (eff_len - k + 1).unsqueeze(1)  # [N, 1]
            win_mask = pos_idx[:num_win].unsqueeze(0) < valid_win  # [N, num_win]
            c_masked = c.masked_fill(~win_mask.unsqueeze(1), float("-inf"))
            p = c_masked.max(dim=2).values  # [N, F]
            p = torch.where((char_lens == 0).unsqueeze(1), torch.zeros_like(p), p)
            pooled.append(p)
        return torch.cat(pooled, dim=-1)

    def forward_emissions(self, batch: Dict[str, torch.Tensor]) -> torch.Tensor:
        B, T = batch["lemma_ids"].shape
        mask = batch["mask"]  # [B, T] bool

        lemma_e = self.lemma_emb(batch["lemma_ids"])
        word_e = self.word_emb(batch["word_ids"])
        char_e = self._compute_char_cnn(
            batch["char_ids"].view(B * T, -1), batch["char_lens"].view(B * T)
        ).view(B, T, -1)
        shape_e = self.shape_emb(batch["shape_ids"])
        pos_e = self.pos_emb(batch["pos_ids"])
        sec_pos_e = self.sec_pos_emb(batch["sec_pos_ids"])
        case_e = self.case_emb(batch["case_ids"])
        lex_e = self.lex_hint_emb(batch["lex_hint_ids"])

        x = torch.cat([lemma_e, word_e, char_e, shape_e, pos_e, sec_pos_e, case_e, lex_e], dim=-1)
        x = self.feat_dropout(x)
        h = F.relu(self.in_ln(self.in_proj(x)))

        for block in self.blocks:
            h = block(h, mask)

        h = self.out_dropout(h)
        emissions = self.emit(h)
        return emissions

    def loss(
        self,
        batch: Dict[str, torch.Tensor],
        sample_weights: Optional[torch.Tensor] = None,
    ) -> torch.Tensor:
        emissions = self.forward_emissions(batch)
        return self.crf.neg_log_likelihood(
            emissions, batch["tag_ids"], batch["mask"], sample_weights=sample_weights
        )

    @torch.no_grad()
    def predict(self, batch: Dict[str, torch.Tensor]) -> Tuple[torch.Tensor, List[List[int]]]:
        emissions = self.forward_emissions(batch)
        paths = self.crf.decode(emissions, batch["mask"])
        return emissions, paths


# ==================== Batch Collation ====================

def encode_record(
    rec: dict,
    vocabs: ZnerVocabs,
    max_char_len: int,
    word_dropout: float = 0.0,
    rng: Optional[np.random.Generator] = None,
) -> dict:
    tokens = rec["tokens"]
    n = len(tokens)
    l2i = vocabs.lemma2id
    w2i = vocabs.word2id
    c2i = vocabs.char2id
    p2i = vocabs.pos2id
    sp2i = vocabs.sec_pos2id
    ca2i = vocabs.case2id
    t2i = vocabs.tag2id

    lemma_ids = np.fromiter((l2i.get(s, 1) for s in rec["lemma_lower"]), dtype=np.int64, count=n)
    word_ids = np.fromiter((w2i.get(s, 1) for s in rec["word_lower"]), dtype=np.int64, count=n)
    if word_dropout > 0.0 and rng is not None:
        drop_l = (lemma_ids > 1) & (rng.random(n) < word_dropout)
        drop_w = (word_ids > 1) & (rng.random(n) < word_dropout)
        lemma_ids = np.where(drop_l, 1, lemma_ids)
        word_ids = np.where(drop_w, 1, word_ids)

    char_lens = np.empty(n, dtype=np.int64)
    sent_max_c = max(CHAR_KERNELS)
    clipped_chars = []
    for i, surf in enumerate(tokens):
        clipped = surf[:max_char_len]
        cl = len(clipped)
        char_lens[i] = cl
        if cl > sent_max_c:
            sent_max_c = cl
        clipped_chars.append(clipped)

    char_ids = np.zeros((n, sent_max_c), dtype=np.int64)
    for i, clipped in enumerate(clipped_chars):
        for j, ch in enumerate(clipped):
            char_ids[i, j] = c2i.get(ch, 1)

    shape_ids = np.fromiter(
        (min(NUM_SHAPES - 1, max(0, int(s))) for s in rec["shape_id"]), dtype=np.int64, count=n
    )
    pos_ids = np.fromiter((p2i.get(p, 0) for p in rec["pos"]), dtype=np.int64, count=n)
    sec_pos_ids = np.fromiter((sp2i.get(p, 0) for p in rec["sec_pos"]), dtype=np.int64, count=n)
    case_ids = np.fromiter((ca2i.get(c, 0) for c in rec["case_tag"]), dtype=np.int64, count=n)
    lex_hint_ids = np.fromiter(
        (min(NUM_LEX_HINTS - 1, max(0, int(h))) for h in rec["lex_hint_id"]), dtype=np.int64, count=n
    )

    raw_tags = rec.get("tags")
    if raw_tags is not None:
        tag_ids = np.fromiter((t2i.get(t, 0) for t in raw_tags), dtype=np.int64, count=n)
    else:
        tag_ids = np.zeros(n, dtype=np.int64)

    return {
        "len": n,
        "max_c": sent_max_c,
        "lemma_ids": lemma_ids,
        "word_ids": word_ids,
        "char_ids": char_ids,
        "char_lens": char_lens,
        "shape_ids": shape_ids,
        "pos_ids": pos_ids,
        "sec_pos_ids": sec_pos_ids,
        "case_ids": case_ids,
        "lex_hint_ids": lex_hint_ids,
        "tag_ids": tag_ids,
        "weight": float(rec.get("weight", 1.0)),
    }


def collate_batch(
    items: Sequence[dict],
    device: torch.device,
    word_dropout: float = 0.0,
) -> Dict[str, torch.Tensor]:
    B = len(items)
    T = max(it["len"] for it in items)
    L = max(it["max_c"] for it in items)

    lemma_ids = np.zeros((B, T), dtype=np.int64)
    word_ids = np.zeros((B, T), dtype=np.int64)
    char_ids = np.zeros((B, T, L), dtype=np.int64)
    char_lens = np.zeros((B, T), dtype=np.int64)
    shape_ids = np.zeros((B, T), dtype=np.int64)
    pos_ids = np.zeros((B, T), dtype=np.int64)
    sec_pos_ids = np.zeros((B, T), dtype=np.int64)
    case_ids = np.zeros((B, T), dtype=np.int64)
    lex_hint_ids = np.zeros((B, T), dtype=np.int64)
    tag_ids = np.zeros((B, T), dtype=np.int64)
    mask = np.zeros((B, T), dtype=bool)
    weights = np.ones((B,), dtype=np.float32)

    for b, it in enumerate(items):
        n = it["len"]
        mc = it["max_c"]
        lemma_ids[b, :n] = it["lemma_ids"]
        word_ids[b, :n] = it["word_ids"]
        char_ids[b, :n, :mc] = it["char_ids"]
        char_lens[b, :n] = it["char_lens"]
        shape_ids[b, :n] = it["shape_ids"]
        pos_ids[b, :n] = it["pos_ids"]
        sec_pos_ids[b, :n] = it["sec_pos_ids"]
        case_ids[b, :n] = it["case_ids"]
        lex_hint_ids[b, :n] = it["lex_hint_ids"]
        tag_ids[b, :n] = it["tag_ids"]
        mask[b, :n] = True
        weights[b] = it.get("weight", 1.0)

    lemma_t = torch.from_numpy(lemma_ids).to(device)
    word_t = torch.from_numpy(word_ids).to(device)
    if word_dropout > 0.0:
        drop_l = (lemma_t > 1) & (torch.rand(lemma_t.shape, device=device) < word_dropout)
        drop_w = (word_t > 1) & (torch.rand(word_t.shape, device=device) < word_dropout)
        lemma_t = torch.where(drop_l, torch.ones_like(lemma_t), lemma_t)
        word_t = torch.where(drop_w, torch.ones_like(word_t), word_t)

    return {
        "lemma_ids": lemma_t,
        "word_ids": word_t,
        "char_ids": torch.from_numpy(char_ids).to(device),
        "char_lens": torch.from_numpy(char_lens).to(device),
        "shape_ids": torch.from_numpy(shape_ids).to(device),
        "pos_ids": torch.from_numpy(pos_ids).to(device),
        "sec_pos_ids": torch.from_numpy(sec_pos_ids).to(device),
        "case_ids": torch.from_numpy(case_ids).to(device),
        "lex_hint_ids": torch.from_numpy(lex_hint_ids).to(device),
        "tag_ids": torch.from_numpy(tag_ids).to(device),
        "mask": torch.from_numpy(mask).to(device),
        "weights": torch.from_numpy(weights).to(device),
    }


# ==================== Strict CoNLL Span Evaluation ====================

def extract_spans(tags: Sequence[str]) -> set:
    spans = set()
    open_start = -1
    open_type = None
    for i, tag in enumerate(tags):
        p, etype = _parse_tag(tag)
        if p == "O":
            if open_start >= 0:
                spans.add((open_type, open_start, i))
                open_start = -1
                open_type = None
        elif p == "S":
            if open_start >= 0:
                spans.add((open_type, open_start, i))
                open_start = -1
                open_type = None
            spans.add((etype, i, i + 1))
        elif p == "B":
            if open_start >= 0:
                spans.add((open_type, open_start, i))
            open_start = i
            open_type = etype
        elif p == "I":
            if open_start < 0 or etype != open_type:
                if open_start >= 0:
                    spans.add((open_type, open_start, i))
                open_start = i
                open_type = etype
        elif p == "E":
            if open_start >= 0 and etype == open_type:
                spans.add((open_type, open_start, i + 1))
            else:
                if open_start >= 0:
                    spans.add((open_type, open_start, i))
                spans.add((etype, i, i + 1))
            open_start = -1
            open_type = None
    if open_start >= 0:
        spans.add((open_type, open_start, len(tags)))
    return spans


def compute_strict_f1(
    gold_seqs: Sequence[Sequence[str]], pred_seqs: Sequence[Sequence[str]]
) -> dict:
    from collections import defaultdict

    tp = defaultdict(int)
    fp = defaultdict(int)
    fn = defaultdict(int)
    types = set()

    for g_tags, p_tags in zip(gold_seqs, pred_seqs):
        g_spans = extract_spans(g_tags)
        p_spans = extract_spans(p_tags)
        for s in g_spans:
            types.add(s[0])
            if s in p_spans:
                tp[s[0]] += 1
            else:
                fn[s[0]] += 1
        for s in p_spans:
            types.add(s[0])
            if s not in g_spans:
                fp[s[0]] += 1

    per_type = {}
    tot_tp = tot_fp = tot_fn = 0
    f1_sum = 0.0
    for t in sorted(types):
        c_tp, c_fp, c_fn = tp[t], fp[t], fn[t]
        tot_tp += c_tp
        tot_fp += c_fp
        tot_fn += c_fn
        p = c_tp / (c_tp + c_fp) if (c_tp + c_fp) > 0 else 0.0
        r = c_tp / (c_tp + c_fn) if (c_tp + c_fn) > 0 else 0.0
        f1 = 2 * p * r / (p + r) if (p + r) > 0 else 0.0
        f1_sum += f1
        per_type[t] = {"p": p, "r": r, "f1": f1, "support": c_tp + c_fn}

    micro_p = tot_tp / (tot_tp + tot_fp) if (tot_tp + tot_fp) > 0 else 0.0
    micro_r = tot_tp / (tot_tp + tot_fn) if (tot_tp + tot_fn) > 0 else 0.0
    micro_f1 = 2 * micro_p * micro_r / (micro_p + micro_r) if (micro_p + micro_r) > 0 else 0.0
    macro_f1 = f1_sum / len(types) if types else 0.0
    return {
        "micro_p": micro_p,
        "micro_r": micro_r,
        "micro_f1": micro_f1,
        "macro_f1": macro_f1,
        "per_type": per_type,
    }


# ==================== ZNER v1 Binary Exporter ====================

def _write_utf8(f, s: str) -> None:
    b = s.encode("utf-8")
    f.write(struct.pack(">i", len(b)))
    f.write(b)


def _write_vocab(f, vocab: Sequence[str]) -> None:
    f.write(struct.pack(">i", len(vocab)))
    for s in vocab:
        _write_utf8(f, s)


def _write_float_array(f, arr: np.ndarray) -> None:
    arr32 = np.ascontiguousarray(arr, dtype=">f4")
    f.write(arr32.tobytes())


def _write_matrix(f, mat: np.ndarray, quantize_int8: bool) -> None:
    mat = np.asarray(mat, dtype=np.float32)
    assert mat.ndim == 2
    rows, cols = mat.shape
    if not quantize_int8:
        f.write(struct.pack(">Bii", DTYPE_FP32, rows, cols))
        _write_float_array(f, mat.reshape(-1))
        return

    f.write(struct.pack(">Bii", DTYPE_INT8, rows, cols))
    max_abs = np.max(np.abs(mat), axis=1)  # [rows]
    scales = np.where(max_abs > 0.0, max_abs / 127.0, 0.0).astype(np.float32)
    inv_scales = np.where(max_abs > 0.0, 127.0 / np.where(max_abs > 0.0, max_abs, 1.0), 0.0)
    # Match Java Math.round(x) = floor(x + 0.5)
    q = np.floor(mat * inv_scales[:, None] + 0.5).clip(-127, 127).astype(np.int8)
    _write_float_array(f, scales)
    f.write(np.ascontiguousarray(q).tobytes())


def export_zner(
    model: ZnerIdcnnCrf,
    out_path: str | Path,
    quantize_int8: bool = True,
) -> Path:
    """Exports `ZnerIdcnnCrf` to ZNER v1 binary format (`.bin` or `.bin.gz`)."""
    out_path = Path(out_path)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    cfg = model.config
    vocabs = model.vocabs

    opener = gzip.open if str(out_path).endswith(".gz") else open
    with opener(out_path, "wb") as f:
        f.write(struct.pack(">ii", ZNER_MAGIC, ZNER_VERSION))
        f.write(
            struct.pack(
                ">iiiiiiiiiiii",
                cfg.lemma_dim,
                cfg.word_dim,
                cfg.char_dim,
                cfg.char_filters,
                cfg.max_char_len,
                cfg.shape_dim,
                cfg.pos_dim,
                cfg.sec_pos_dim,
                cfg.case_dim,
                cfg.lex_hint_dim,
                cfg.hidden_dim,
                len(cfg.dilations),
            )
        )
        for d in cfg.dilations:
            f.write(struct.pack(">i", d))

        _write_vocab(f, vocabs.lemma)
        _write_vocab(f, vocabs.word)
        _write_vocab(f, vocabs.char)
        _write_vocab(f, vocabs.pos)
        _write_vocab(f, vocabs.sec_pos)
        _write_vocab(f, vocabs.case_tag)
        _write_vocab(f, vocabs.tags)

        # Quantize large embeddings and compute layers; keep tiny categorical tables FP32
        _write_matrix(f, model.lemma_emb.weight.detach().cpu().numpy(), quantize_int8)
        _write_matrix(f, model.word_emb.weight.detach().cpu().numpy(), quantize_int8)
        _write_matrix(f, model.char_emb.weight.detach().cpu().numpy(), quantize_int8)
        _write_matrix(f, model.shape_emb.weight.detach().cpu().numpy(), False)
        _write_matrix(f, model.pos_emb.weight.detach().cpu().numpy(), False)
        _write_matrix(f, model.sec_pos_emb.weight.detach().cpu().numpy(), False)
        _write_matrix(f, model.case_emb.weight.detach().cpu().numpy(), False)
        _write_matrix(f, model.lex_hint_emb.weight.detach().cpu().numpy(), False)

        # CharCNN: PyTorch weight is [filters, char_dim, k]; Java window is [k, char_dim] contiguous!
        for conv in model.char_convs:
            w = conv.weight.detach().cpu().numpy()  # [F, C, k]
            w_java = np.transpose(w, (0, 2, 1)).reshape(w.shape[0], -1)  # [F, k * C]
            _write_matrix(f, w_java, quantize_int8)
            _write_float_array(f, conv.bias.detach().cpu().numpy())

        # Input projection + LayerNorm
        _write_matrix(f, model.in_proj.weight.detach().cpu().numpy(), quantize_int8)
        _write_float_array(f, model.in_proj.bias.detach().cpu().numpy())
        _write_float_array(f, model.in_ln.weight.detach().cpu().numpy())
        _write_float_array(f, model.in_ln.bias.detach().cpu().numpy())

        # Dilated residual conv blocks
        for block in model.blocks:
            w = block.conv.weight.detach().cpu().numpy()  # [D, D, 3]
            _write_matrix(f, w[:, :, 0], quantize_int8)  # wLeft  (t - d)
            _write_matrix(f, w[:, :, 1], quantize_int8)  # wMid   (t)
            _write_matrix(f, w[:, :, 2], quantize_int8)  # wRight (t + d)
            _write_float_array(f, block.conv.bias.detach().cpu().numpy())
            _write_float_array(f, block.ln.weight.detach().cpu().numpy())
            _write_float_array(f, block.ln.bias.detach().cpu().numpy())

        # Emission head (keep FP32 for exact CRF margin preservation; tiny matrix)
        _write_matrix(f, model.emit.weight.detach().cpu().numpy(), False)
        _write_float_array(f, model.emit.bias.detach().cpu().numpy())

        # CRF transitions (FP32)
        _write_float_array(f, model.crf.transitions.detach().cpu().numpy().reshape(-1))
        _write_float_array(f, model.crf.start_transitions.detach().cpu().numpy())
        _write_float_array(f, model.crf.end_transitions.detach().cpu().numpy())

    return out_path
