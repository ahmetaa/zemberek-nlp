#!/usr/bin/env python3
"""
Trains Zemberek's pure-Java ZNER v1 IDCNN-CRF student model (`ZnerIdcnnCrf`) on
Zemberek-aligned gold JSONL + optional distilled silver JSONL, evaluates strict CoNLL
entity-level F1, and exports FP32 & INT8 `.bin.gz` models for `zemberek-ner`.
"""

from __future__ import annotations

import argparse
import json
import math
import random
import time
from pathlib import Path
from typing import Dict, List, Optional, Sequence

import numpy as np
import torch

from model_zner import (
    PRESETS,
    ZnerConfig,
    ZnerIdcnnCrf,
    ZnerVocabs,
    build_vocabs,
    collate_batch,
    compute_strict_f1,
    encode_record,
    export_zner,
)


def load_jsonl(path: Path) -> List[dict]:
    records = []
    with open(path, "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if line:
                records.append(json.loads(line))
    return records


def init_from_fasttext(
    model: ZnerIdcnnCrf,
    fasttext_path: Path,
    max_lines: int = 400000,
) -> None:
    """Initializes lemma and word embeddings from a Turkish fastText `.vec` file via SVD projection."""
    needed = set(model.vocabs.lemma[2:]) | set(model.vocabs.word[2:])
    found: Dict[str, np.ndarray] = {}
    dim = None

    print(f"Loading fastText vectors from {fasttext_path} for {len(needed)} vocab entries...")
    with open(fasttext_path, "r", encoding="utf-8", errors="ignore") as f:
        header = f.readline().strip().split()
        if len(header) == 2 and header[0].isdigit():
            dim = int(header[1])
        else:
            f.seek(0)
        for idx, line in enumerate(f):
            if idx >= max_lines:
                break
            parts = line.rstrip().split(" ")
            w = parts[0]
            if w in needed:
                vec = np.asarray(parts[1:], dtype=np.float32)
                if dim is None:
                    dim = vec.shape[0]
                if vec.shape[0] == dim:
                    found[w] = vec

    if not found or dim is None:
        print("Warning: no overlapping fastText vectors found.")
        return

    # Fit shared PCA/SVD projection from fastText dim -> lemma_dim / word_dim,
    # safely padding with deterministic random orthogonal rows when rank < target_dim.
    mat = np.stack(list(found.values()), axis=0)
    if len(mat) >= 2:
        centered = mat - mat.mean(axis=0, keepdims=True)
        _, _, vt = np.linalg.svd(centered[: min(len(centered), 8000)], full_matrices=False)
    else:
        vt = np.empty((0, dim), dtype=np.float32)

    proj_rng = np.random.default_rng(42)

    def make_projection(target_dim: int) -> np.ndarray:
        avail = min(vt.shape[0], target_dim)
        rows = []
        if avail > 0:
            rows.append(vt[:avail])
        if avail < target_dim:
            extra = proj_rng.standard_normal((target_dim - avail, dim)).astype(np.float32)
            extra /= np.linalg.norm(extra, axis=1, keepdims=True).clip(min=1e-6)
            rows.append(extra)
        return np.vstack(rows).T  # [dim, target_dim]

    def fill_emb(emb: torch.nn.Embedding, vocab: Sequence[str], target_dim: int) -> int:
        proj = make_projection(target_dim)
        hits = 0
        with torch.no_grad():
            for i, w in enumerate(vocab):
                if i < 2:
                    continue
                v = found.get(w)
                if v is not None:
                    pv = v @ proj
                    norm = np.linalg.norm(pv)
                    if norm > 0:
                        pv = pv / norm * 0.5
                    emb.weight[i] = torch.from_numpy(pv.astype(np.float32))
                    hits += 1
        return hits

    l_hits = fill_emb(model.lemma_emb, model.vocabs.lemma, model.config.lemma_dim)
    w_hits = fill_emb(model.word_emb, model.vocabs.word, model.config.word_dim)
    print(f"Initialized fastText embeddings: lemma={l_hits}/{len(model.vocabs.lemma)}, "
          f"word={w_hits}/{len(model.vocabs.word)}")


def make_length_bucket_batches(
    encoded: Sequence[dict],
    batch_size: int,
    rng: Optional[np.random.Generator] = None,
    jitter: float = 3.0,
) -> List[List[int]]:
    """Groups indices of similar sentence length into mini-batches to minimize CRF/Conv padding."""
    n = len(encoded)
    if n == 0:
        return []
    lengths = np.fromiter((it["len"] for it in encoded), dtype=np.float32, count=n)
    if rng is not None and jitter > 0.0:
        keys = lengths + rng.uniform(-jitter, jitter, size=n).astype(np.float32)
    else:
        keys = lengths
    order = np.argsort(keys, kind="mergesort")
    batches = [order[i : i + batch_size].tolist() for i in range(0, n, batch_size)]
    if rng is not None:
        perm = rng.permutation(len(batches))
        batches = [batches[i] for i in perm]
    return batches


@torch.no_grad()
def evaluate_model(
    model: ZnerIdcnnCrf,
    encoded: Sequence[dict],
    gold_seqs: Sequence[Sequence[str]],
    batch_size: int,
    device: torch.device,
) -> dict:
    model.eval()
    vocabs = model.vocabs
    pred_seqs: List[Optional[List[str]]] = [None] * len(encoded)

    # Sort by length for fast batched inference, then scatter back to original order
    for idxs in make_length_bucket_batches(encoded, batch_size, rng=None):
        batch = collate_batch([encoded[i] for i in idxs], device)
        _, paths = model.predict(batch)
        for idx, p in zip(idxs, paths):
            pred_seqs[idx] = [vocabs.tags[t] for t in p]

    return compute_strict_f1(gold_seqs, pred_seqs)


@torch.no_grad()
def dump_parity_reference(
    model: ZnerIdcnnCrf,
    records: Sequence[dict],
    out_path: Path,
    device: torch.device,
    limit: int = 50,
) -> None:
    model.eval()
    vocabs = model.vocabs
    subset = records[:limit]
    refs = []
    for r in subset:
        enc = encode_record(r, vocabs, model.config.max_char_len)
        batch = collate_batch([enc], device)
        emissions, paths = model.predict(batch)
        em = emissions[0, : len(r["tokens"])].detach().cpu().numpy().reshape(-1).tolist()
        tags = [vocabs.tags[i] for i in paths[0]]
        refs.append({"emissions": em, "tags": tags})
    out_path.parent.mkdir(parents=True, exist_ok=True)
    with open(out_path, "w", encoding="utf-8") as f:
        json.dump(refs, f)
    print(f"Saved PyTorch parity reference ({len(refs)} sentences) -> {out_path}")


def main() -> None:
    ap = argparse.ArgumentParser(description="Train Zemberek ZNER v1 IDCNN-CRF student model")
    ap.add_argument("--train", required=True, help="Gold aligned train.jsonl")
    ap.add_argument("--dev", required=True, help="Gold aligned dev.jsonl")
    ap.add_argument("--test", default=None, help="Optional gold aligned test.jsonl")
    ap.add_argument("--silver", default=None, help="Optional distilled silver_train.jsonl")
    ap.add_argument("--silver-weight", type=float, default=0.65, help="Loss weight multiplier for silver data")
    ap.add_argument("--gold-upsample", type=int, default=2, help="Repeat gold train set N times when --silver is used")
    ap.add_argument("--preset", choices=list(PRESETS.keys()), default="medium")
    ap.add_argument("--max-lemma", type=int, default=32000)
    ap.add_argument("--max-word", type=int, default=32000)
    ap.add_argument("--min-freq", type=int, default=2)
    ap.add_argument("--fasttext", default=None, help="Optional Turkish fastText .vec file")
    ap.add_argument("--epochs", type=int, default=30)
    ap.add_argument("--patience", type=int, default=6, help="Early stopping patience in epochs (0 = disabled)")
    ap.add_argument("--batch-size", type=int, default=48)
    ap.add_argument("--lr", type=float, default=2.5e-3)
    ap.add_argument("--weight-decay", type=float, default=1e-2)
    ap.add_argument("--word-dropout", type=float, default=0.15)
    ap.add_argument("--seed", type=int, default=42)
    ap.add_argument("--out-dir", default="out_zner")
    ap.add_argument("--resume", default=None, help="Resume from saved checkpoint .pt")
    ap.add_argument("--dump-parity", default=None, help="Optional JSON path for Java parity verification")
    args = ap.parse_args()

    random.seed(args.seed)
    np.random.seed(args.seed)
    torch.manual_seed(args.seed)

    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)

    gold_train = load_jsonl(Path(args.train))
    dev_recs = load_jsonl(Path(args.dev))
    test_recs = load_jsonl(Path(args.test)) if args.test else None

    for r in gold_train:
        r["weight"] = 1.0

    silver_train: List[dict] = []
    if args.silver:
        silver_train = load_jsonl(Path(args.silver))
        for r in silver_train:
            r["weight"] = float(r.get("weight", 1.0)) * args.silver_weight

    preset_name = args.preset
    if args.resume:
        ckpt = torch.load(args.resume, map_location="cpu", weights_only=False)
        cfg = ZnerConfig(**ckpt["config"])
        vocabs = ZnerVocabs(**ckpt["vocabs"])
        preset_name = ckpt.get("preset", args.preset)
        model = ZnerIdcnnCrf(cfg, vocabs).to(device)
        model.load_state_dict(ckpt["state_dict"])
        print(f"Resumed model ({preset_name}) from {args.resume}")
    else:
        cfg = PRESETS[args.preset]
        vocab_source = gold_train + silver_train
        vocabs = build_vocabs(
            vocab_source,
            max_lemma=args.max_lemma,
            max_word=args.max_word,
            min_freq=args.min_freq,
        )
        model = ZnerIdcnnCrf(cfg, vocabs).to(device)
        if args.fasttext:
            init_from_fasttext(model, Path(args.fasttext))

    n_params = sum(p.numel() for p in model.parameters())
    print(
        f"ZNER preset={preset_name} | params={n_params:,} | "
        f"lemma={len(vocabs.lemma)} word={len(vocabs.word)} char={len(vocabs.char)} "
        f"tags={len(vocabs.tags)} | device={device}"
    )

    if silver_train:
        train_pool = gold_train * max(1, args.gold_upsample) + silver_train
    else:
        train_pool = list(gold_train)
    print(
        f"Training pool: {len(train_pool)} sentences "
        f"(gold={len(gold_train)} x {args.gold_upsample if silver_train else 1}, "
        f"silver={len(silver_train)})"
    )

    # Pre-encode all splits once (word dropout is applied vectorized on GPU per batch)
    t_enc = time.perf_counter()
    train_encoded = (
        [encode_record(r, vocabs, cfg.max_char_len) for r in train_pool]
        if args.epochs > 0
        else []
    )
    dev_encoded = [encode_record(r, vocabs, cfg.max_char_len) for r in dev_recs]
    dev_gold = [r["tags"] for r in dev_recs]
    test_encoded = (
        [encode_record(r, vocabs, cfg.max_char_len) for r in test_recs]
        if test_recs
        else None
    )
    test_gold = [r["tags"] for r in test_recs] if test_recs else None
    print(f"Pre-encoded splits in {time.perf_counter() - t_enc:.2f}s")

    optimizer = torch.optim.AdamW(
        model.parameters(), lr=args.lr, weight_decay=args.weight_decay
    )
    steps_per_epoch = math.ceil(len(train_pool) / args.batch_size)
    total_steps = steps_per_epoch * max(1, args.epochs)
    warmup_steps = max(1, int(0.08 * total_steps))

    def lr_lambda(step: int) -> float:
        if step < warmup_steps:
            return float(step + 1) / float(warmup_steps)
        progress = (step - warmup_steps) / max(1, total_steps - warmup_steps)
        return 0.05 + 0.95 * 0.5 * (1.0 + math.cos(math.pi * progress))

    scheduler = torch.optim.lr_scheduler.LambdaLR(optimizer, lr_lambda)
    rng = np.random.default_rng(args.seed)

    best_dev_f1 = -1.0
    best_ckpt = out_dir / f"ner_tr_{preset_name}_best.pt"
    saved_best = False
    no_improve = 0

    for epoch in range(1, args.epochs + 1):
        t0 = time.perf_counter()
        model.train()
        batches = make_length_bucket_batches(train_encoded, args.batch_size, rng=rng)
        tot_loss = 0.0
        n_batches = 0

        for idxs in batches:
            batch = collate_batch(
                [train_encoded[i] for i in idxs],
                device,
                word_dropout=args.word_dropout,
            )
            optimizer.zero_grad(set_to_none=True)
            loss = model.loss(batch, sample_weights=batch["weights"])
            loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 5.0)
            optimizer.step()
            scheduler.step()
            tot_loss += float(loss.item())
            n_batches += 1

        dev_metrics = evaluate_model(model, dev_encoded, dev_gold, args.batch_size * 2, device)
        dev_f1 = dev_metrics["micro_f1"]
        elapsed = time.perf_counter() - t0
        improved = dev_f1 > best_dev_f1
        if improved:
            best_dev_f1 = dev_f1
            no_improve = 0
            torch.save(
                {
                    "preset": preset_name,
                    "config": cfg.__dict__,
                    "vocabs": {
                        "lemma": vocabs.lemma,
                        "word": vocabs.word,
                        "char": vocabs.char,
                        "pos": vocabs.pos,
                        "sec_pos": vocabs.sec_pos,
                        "case_tag": vocabs.case_tag,
                        "tags": vocabs.tags,
                    },
                    "state_dict": model.state_dict(),
                    "best_dev_f1": best_dev_f1,
                },
                best_ckpt,
            )
            saved_best = True
        else:
            no_improve += 1

        mark = " *" if improved else ""
        print(
            f"[Epoch {epoch:02d}/{args.epochs}] loss={tot_loss / max(1, n_batches):.4f} "
            f"dev_micro_F1={dev_f1 * 100:.2f}% (P={dev_metrics['micro_p'] * 100:.2f}%, "
            f"R={dev_metrics['micro_r'] * 100:.2f}%) dev_macro_F1={dev_metrics['macro_f1'] * 100:.2f}% "
            f"({elapsed:.1f}s){mark}"
        )

        if args.patience > 0 and no_improve >= args.patience:
            print(
                f"Early stopping after {epoch} epochs (no dev_micro_F1 improvement for "
                f"{args.patience} epochs; best={best_dev_f1 * 100:.2f}%)."
            )
            break

    # Load best checkpoint from this run (if trained) for final evaluation & export
    if saved_best and best_ckpt.exists():
        ckpt = torch.load(best_ckpt, map_location=device, weights_only=False)
        model.load_state_dict(ckpt["state_dict"])

    if test_encoded is not None and test_gold is not None:
        test_metrics = evaluate_model(model, test_encoded, test_gold, args.batch_size * 2, device)
        print(
            f"\n[TEST] MICRO F1={test_metrics['micro_f1'] * 100:.2f}% "
            f"(P={test_metrics['micro_p'] * 100:.2f}%, R={test_metrics['micro_r'] * 100:.2f}%) "
            f"| MACRO F1={test_metrics['macro_f1'] * 100:.2f}%"
        )
        for t, m in test_metrics["per_type"].items():
            print(
                f"  {t:<12} P={m['p'] * 100:6.2f}% R={m['r'] * 100:6.2f}% "
                f"F1={m['f1'] * 100:6.2f}% (n={m['support']})"
            )

    fp32_path = export_zner(model, out_dir / f"ner_tr_{preset_name}_fp32.bin.gz", quantize_int8=False)
    int8_path = export_zner(model, out_dir / f"ner_tr_{preset_name}_int8.bin.gz", quantize_int8=True)
    print(
        f"\nExported ZNER models:\n"
        f"  FP32: {fp32_path} ({fp32_path.stat().st_size / (1024 * 1024):.2f} MB)\n"
        f"  INT8: {int8_path} ({int8_path.stat().st_size / (1024 * 1024):.2f} MB)"
    )

    if args.dump_parity:
        target = test_recs if test_recs else dev_recs
        dump_parity_reference(model, target, Path(args.dump_parity), device)


if __name__ == "__main__":
    main()
