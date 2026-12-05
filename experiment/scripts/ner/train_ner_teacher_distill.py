#!/usr/bin/env python3
"""
Teacher training and confidence-filtered silver BIOES distillation for Zemberek ZNER.

Supports two workflows:
  1. `bert` (default): Fine-tune a Turkish/multilingual Transformer token classifier
     (e.g. `dbmdz/bert-base-turkish-cased` or `xlm-roberta-large`) on gold aligned JSONL
     OR load an existing pretrained Turkish NER checkpoint (e.g. `savasy/bert-base-turkish-ner-cased`),
     then auto-label a large Zemberek-aligned unlabeled Turkish corpus with confidence filtering.
  2. `gliner`: Zero-shot/multitask 7-type semantic NER distillation
     (`PER, ORG, LOC, EVENT, PRODUCT, WORK_OF_ART, MISC`) using batched GLiNER multilingual
     (e.g. `urchade/gliner_multi-v2.1`) with uncertain-span sentence filtering.

Output is a Zemberek-aligned JSONL file (`silver_train.jsonl`) with strictly valid BIOES tags
and per-sentence confidence weights ready for `train_ner_student.py --silver`.
"""

from __future__ import annotations

import argparse
import json
import math
from pathlib import Path
from typing import Dict, List, Optional, Sequence, Tuple

import numpy as np
import torch
from torch.utils.data import DataLoader, Dataset

from model_zner import compute_strict_f1

DEFAULT_7TYPE_LABELS = {
    "PER": "person",
    "ORG": "organization",
    "LOC": "location",
    "EVENT": "event",
    "PRODUCT": "product",
    "WORK_OF_ART": "work of art",
    "MISC": "nationality or language or miscellaneous entity",
}

DEFAULT_TYPE_NORMALIZE = {
    "PERSON": "PER",
    "PER": "PER",
    "ORGANIZATION": "ORG",
    "ORG": "ORG",
    "LOCATION": "LOC",
    "LOC": "LOC",
    "GPE": "LOC",
    "FAC": "LOC",
    "EVENT": "EVENT",
    "PRODUCT": "PRODUCT",
    "WORK_OF_ART": "WORK_OF_ART",
    "WOA": "WORK_OF_ART",
    "MISC": "MISC",
}


def load_jsonl(path: Path) -> List[dict]:
    records = []
    with open(path, "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if line:
                records.append(json.loads(line))
    return records


def save_jsonl(records: Sequence[dict], path: Path) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        for r in records:
            f.write(json.dumps(r, ensure_ascii=False) + "\n")


def bio_to_bioes(tags: Sequence[str], normalize_types: bool = True) -> List[str]:
    """Converts BIO / BIOES tags to strictly valid BIOES."""
    n = len(tags)
    bio = []
    prev_type = None
    for raw in tags:
        raw = raw.strip()
        if raw == "O" or len(raw) < 3 or raw[1] not in ("-", "_"):
            bio.append("O")
            prev_type = None
            continue
        p = raw[0].upper()
        etype = raw[2:].upper()
        if normalize_types:
            etype = DEFAULT_TYPE_NORMALIZE.get(etype, etype)
        if p in ("B", "S", "U"):
            bio.append(f"B-{etype}")
            prev_type = etype
        elif p in ("I", "E", "L"):
            if etype == prev_type:
                bio.append(f"I-{etype}")
            else:
                bio.append(f"B-{etype}")
                prev_type = etype
        else:
            bio.append("O")
            prev_type = None

    out = []
    for i, cur in enumerate(bio):
        if cur == "O":
            out.append("O")
            continue
        p, etype = cur[0], cur[2:]
        next_cont = i + 1 < n and bio[i + 1] == f"I-{etype}"
        if p == "B":
            out.append(f"B-{etype}" if next_cont else f"S-{etype}")
        else:
            out.append(f"I-{etype}" if next_cont else f"E-{etype}")
    return out


class HfNerDataset(Dataset):
    def __init__(
        self,
        records: Sequence[dict],
        tokenizer,
        tag2id: Optional[Dict[str, int]] = None,
        max_len: int = 256,
    ) -> None:
        self.records = list(records)
        self.tokenizer = tokenizer
        self.tag2id = tag2id
        self.max_len = max_len

    def __len__(self) -> int:
        return len(self.records)

    def __getitem__(self, idx: int) -> dict:
        rec = self.records[idx]
        tokens = rec["tokens"]
        enc = self.tokenizer(
            tokens,
            is_split_into_words=True,
            truncation=True,
            max_length=self.max_len,
            return_attention_mask=True,
        )
        word_ids = enc.word_ids()
        item = {
            "input_ids": enc["input_ids"],
            "attention_mask": enc["attention_mask"],
            "word_ids": [-1 if w is None else w for w in word_ids],
            "num_words": len(tokens),
        }
        if self.tag2id is not None and "tags" in rec:
            labels = []
            prev_w = None
            for w in word_ids:
                if w is None or w == prev_w:
                    labels.append(-100)
                else:
                    labels.append(self.tag2id.get(rec["tags"][w], 0))
                prev_w = w
            item["labels"] = labels
        return item


def collate_hf(batch: Sequence[dict], pad_id: int) -> dict:
    max_l = max(len(x["input_ids"]) for x in batch)
    B = len(batch)
    input_ids = torch.full((B, max_l), pad_id, dtype=torch.long)
    attn = torch.zeros((B, max_l), dtype=torch.long)
    word_ids = torch.full((B, max_l), -1, dtype=torch.long)
    has_labels = "labels" in batch[0]
    labels = torch.full((B, max_l), -100, dtype=torch.long) if has_labels else None

    for b, x in enumerate(batch):
        L = len(x["input_ids"])
        input_ids[b, :L] = torch.tensor(x["input_ids"], dtype=torch.long)
        attn[b, :L] = torch.tensor(x["attention_mask"], dtype=torch.long)
        word_ids[b, :L] = torch.tensor(x["word_ids"], dtype=torch.long)
        if has_labels:
            labels[b, :L] = torch.tensor(x["labels"], dtype=torch.long)

    out = {
        "input_ids": input_ids,
        "attention_mask": attn,
        "word_ids": word_ids,
        "num_words": [x["num_words"] for x in batch],
    }
    if has_labels:
        out["labels"] = labels
    return out


@torch.no_grad()
def predict_hf_teacher(
    model,
    tokenizer,
    records: Sequence[dict],
    id2tag: Dict[int, str],
    batch_size: int,
    device: torch.device,
    max_len: int = 256,
) -> Tuple[List[List[str]], List[float]]:
    model.eval()
    ds = HfNerDataset(records, tokenizer, tag2id=None, max_len=max_len)
    loader = DataLoader(
        ds,
        batch_size=batch_size,
        shuffle=False,
        collate_fn=lambda b: collate_hf(b, tokenizer.pad_token_id or 0),
    )

    all_tags: List[List[str]] = []
    all_confs: List[float] = []

    for batch in loader:
        with torch.amp.autocast("cuda", enabled=device.type == "cuda"):
            logits = model(
                input_ids=batch["input_ids"].to(device),
                attention_mask=batch["attention_mask"].to(device),
            ).logits  # [B, L, K]
        probs = torch.softmax(logits.float(), dim=-1).cpu().numpy()
        wids = batch["word_ids"].numpy()

        for b, n_words in enumerate(batch["num_words"]):
            word_tags = ["O"] * n_words
            word_confs = [0.0] * n_words
            seen = set()
            for pos, w in enumerate(wids[b]):
                if w < 0 or w >= n_words or w in seen:
                    continue
                seen.add(w)
                pred_id = int(np.argmax(probs[b, pos]))
                word_tags[w] = id2tag[pred_id]
                word_confs[w] = float(probs[b, pos, pred_id])
            bioes_tags = bio_to_bioes(word_tags, normalize_types=True)
            if len(seen) < n_words:
                # Truncated sentence: assign 0.0 confidence so trailing unvisited words
                # never leak into silver data as false-negative "O" labels.
                sent_conf = 0.0
            else:
                # Sentence confidence = min entity-token confidence (or mean if all O)
                ent_confs = [c for t, c in zip(bioes_tags, word_confs) if t != "O"]
                sent_conf = float(np.min(ent_confs)) if ent_confs else float(np.mean(word_confs))
            all_tags.append(bioes_tags)
            all_confs.append(sent_conf)

    return all_tags, all_confs


def _make_cosine_warmup_scheduler(
    optimizer: torch.optim.Optimizer, warmup_steps: int, total_steps: int
) -> torch.optim.lr_scheduler.LambdaLR:
    total = max(1, total_steps)
    warmup = max(0, min(warmup_steps, total))

    def lr_lambda(step: int) -> float:
        if warmup > 0 and step < warmup:
            return float(step) / float(warmup)
        progress = float(step - warmup) / float(max(1, total - warmup))
        return max(0.0, 0.5 * (1.0 + math.cos(math.pi * min(1.0, progress))))

    return torch.optim.lr_scheduler.LambdaLR(optimizer, lr_lambda)


def train_hf_teacher(args: argparse.Namespace, device: torch.device):
    from transformers import AutoModelForTokenClassification, AutoTokenizer

    train_recs = load_jsonl(Path(args.train))
    dev_recs = load_jsonl(Path(args.dev))

    tag_set = {"O"}
    for r in train_recs:
        tag_set.update(r["tags"])
    tags = ["O"] + sorted(tag_set - {"O"})
    tag2id = {t: i for i, t in enumerate(tags)}
    id2tag = {i: t for i, t in enumerate(tags)}

    tokenizer = AutoTokenizer.from_pretrained(args.teacher_model)
    model = AutoModelForTokenClassification.from_pretrained(
        args.teacher_model,
        num_labels=len(tags),
        id2label=id2tag,
        label2id=tag2id,
        ignore_mismatched_sizes=True,
    ).to(device)

    train_ds = HfNerDataset(train_recs, tokenizer, tag2id=tag2id, max_len=args.max_len)
    train_loader = DataLoader(
        train_ds,
        batch_size=args.batch_size,
        shuffle=True,
        collate_fn=lambda b: collate_hf(b, tokenizer.pad_token_id or 0),
    )

    optimizer = torch.optim.AdamW(model.parameters(), lr=args.lr, weight_decay=0.01)
    total_steps = len(train_loader) * args.epochs
    scheduler = _make_cosine_warmup_scheduler(
        optimizer, warmup_steps=int(0.1 * total_steps), total_steps=total_steps
    )
    scaler = torch.amp.GradScaler("cuda", enabled=device.type == "cuda")

    best_f1 = -1.0
    save_dir = Path(args.save_teacher) if args.save_teacher else Path("teacher_ckpt")
    save_dir.mkdir(parents=True, exist_ok=True)
    gold_dev = [r["tags"] for r in dev_recs]

    for epoch in range(1, args.epochs + 1):
        model.train()
        tot_loss = 0.0
        for batch in train_loader:
            optimizer.zero_grad(set_to_none=True)
            with torch.amp.autocast("cuda", enabled=device.type == "cuda"):
                out = model(
                    input_ids=batch["input_ids"].to(device),
                    attention_mask=batch["attention_mask"].to(device),
                    labels=batch["labels"].to(device),
                )
                loss = out.loss
            scaler.scale(loss).backward()
            scaler.unscale_(optimizer)
            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            scaler.step(optimizer)
            scaler.update()
            scheduler.step()
            tot_loss += float(loss.item())

        pred_dev, _ = predict_hf_teacher(
            model, tokenizer, dev_recs, id2tag, args.eval_batch_size, device, args.max_len
        )
        metrics = compute_strict_f1(gold_dev, pred_dev)
        print(
            f"[Teacher Epoch {epoch}/{args.epochs}] loss={tot_loss / len(train_loader):.4f} "
            f"dev_micro_f1={metrics['micro_f1'] * 100:.2f}% "
            f"dev_macro_f1={metrics['macro_f1'] * 100:.2f}%"
        )
        if metrics["micro_f1"] > best_f1:
            best_f1 = metrics["micro_f1"]
            model.save_pretrained(save_dir)
            tokenizer.save_pretrained(save_dir)

    print(f"Best teacher dev micro-F1: {best_f1 * 100:.2f}% -> {save_dir}")
    best_model = AutoModelForTokenClassification.from_pretrained(save_dir).to(device)
    return best_model, tokenizer, id2tag


def distill_with_gliner(args: argparse.Namespace) -> None:
    """Distills 7-type semantic NER using batched GLiNER with uncertain-span rejection."""
    from gliner import GLiNER

    unlabeled = load_jsonl(Path(args.unlabeled))
    if args.max_silver > 0:
        unlabeled = unlabeled[: args.max_silver]

    gliner = GLiNER.from_pretrained(args.gliner_model)
    if torch.cuda.is_available():
        gliner = gliner.to("cuda")

    label_descriptions = list(DEFAULT_7TYPE_LABELS.values())
    desc_to_type = {v: k for k, v in DEFAULT_7TYPE_LABELS.items()}

    # Query at a lower raw threshold so we can detect and reject sentences that contain
    # uncertain sub-threshold spans (avoiding false-negative all-"O" poisoning).
    raw_threshold = min(0.30, args.min_conf * 0.5)
    batch_size = max(1, args.eval_batch_size)
    has_batch_api = hasattr(gliner, "batch_predict_entities")

    silver: List[dict] = []
    kept = 0
    rejected = 0

    for start in range(0, len(unlabeled), batch_size):
        chunk = unlabeled[start : start + batch_size]
        texts = [rec.get("text") or " ".join(rec["tokens"]) for rec in chunk]
        if has_batch_api:
            batch_spans = gliner.batch_predict_entities(
                texts, label_descriptions, threshold=raw_threshold
            )
        else:
            batch_spans = [
                gliner.predict_entities(t, label_descriptions, threshold=raw_threshold)
                for t in texts
            ]

        for rec, text, spans_pred in zip(chunk, texts, batch_spans):
            # Reject sentences containing any ambiguous span in [raw_threshold, min_conf)
            if any(float(ent["score"]) < args.min_conf for ent in spans_pred):
                rejected += 1
                continue

            tokens = rec["tokens"]
            tok_starts = []
            tok_ends = []
            cursor = 0
            for tok in tokens:
                pos = text.find(tok, cursor)
                if pos < 0:
                    pos = cursor
                tok_starts.append(pos)
                tok_ends.append(pos + len(tok))
                cursor = pos + len(tok)

            bio = ["O"] * len(tokens)
            confs = []
            # Sort by score descending to avoid overlap corruption
            for ent in sorted(spans_pred, key=lambda e: -float(e["score"])):
                etype = desc_to_type.get(ent["label"])
                if not etype:
                    continue
                es, ee = int(ent["start"]), int(ent["end"])
                covered = [
                    i for i, (ts, te) in enumerate(zip(tok_starts, tok_ends)) if te > es and ts < ee
                ]
                if not covered:
                    continue
                if any(bio[i] != "O" for i in covered):
                    continue
                bio[covered[0]] = f"B-{etype}"
                for i in covered[1:]:
                    bio[i] = f"I-{etype}"
                confs.append(float(ent["score"]))

            out_rec = dict(rec)
            out_rec["tags"] = bio_to_bioes(bio, normalize_types=False)
            out_rec["weight"] = round(float(np.min(confs)), 4) if confs else 0.75
            silver.append(out_rec)
            kept += 1

        processed = min(start + batch_size, len(unlabeled))
        if processed % 2000 < batch_size or processed == len(unlabeled):
            print(
                f"[GLiNER] Processed {processed}/{len(unlabeled)} sentences "
                f"(kept={kept}, rejected_uncertain={rejected})..."
            )

    save_jsonl(silver, Path(args.silver_out))
    print(
        f"Wrote {kept} GLiNER 7-type silver sentences (rejected {rejected} uncertain) "
        f"-> {args.silver_out}"
    )


def main() -> None:
    ap = argparse.ArgumentParser(description="Teacher NER training & silver distillation for ZNER")
    ap.add_argument("--mode", choices=["bert", "gliner"], default="bert")
    ap.add_argument("--teacher-model", default="dbmdz/bert-base-turkish-cased")
    ap.add_argument(
        "--pretrained-teacher",
        default=None,
        help="Skip fine-tuning and use an already fine-tuned HF token-classification NER model "
        "(e.g. savasy/bert-base-turkish-ner-cased)",
    )
    ap.add_argument("--gliner-model", default="urchade/gliner_multi-v2.1")
    ap.add_argument("--train", default=None, help="Gold aligned train.jsonl (required for fine-tuning)")
    ap.add_argument("--dev", default=None, help="Gold aligned dev.jsonl (required for fine-tuning)")
    ap.add_argument("--unlabeled", default=None, help="Unlabeled aligned JSONL to silver-label")
    ap.add_argument("--silver-out", default="silver_train.jsonl")
    ap.add_argument("--save-teacher", default="teacher_ckpt")
    ap.add_argument("--epochs", type=int, default=4)
    ap.add_argument("--batch-size", type=int, default=16)
    ap.add_argument("--eval-batch-size", type=int, default=64)
    ap.add_argument("--lr", type=float, default=3e-5)
    ap.add_argument("--max-len", type=int, default=256)
    ap.add_argument("--min-conf", type=float, default=0.80)
    ap.add_argument("--max-silver", type=int, default=0, help="Limit unlabeled sentences (0 = all)")
    args = ap.parse_args()

    if args.mode == "gliner":
        if not args.unlabeled:
            raise ValueError("--unlabeled is required for --mode gliner")
        distill_with_gliner(args)
        return

    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    if args.pretrained_teacher:
        from transformers import AutoModelForTokenClassification, AutoTokenizer

        print(f"Loading pretrained HF NER teacher: {args.pretrained_teacher}")
        tokenizer = AutoTokenizer.from_pretrained(args.pretrained_teacher)
        model = AutoModelForTokenClassification.from_pretrained(args.pretrained_teacher).to(device)
        id2tag = {int(k): v for k, v in model.config.id2label.items()}
    else:
        if not args.train or not args.dev:
            raise ValueError("--train and --dev are required when fine-tuning a teacher")
        model, tokenizer, id2tag = train_hf_teacher(args, device)

    if args.unlabeled:
        unlabeled = load_jsonl(Path(args.unlabeled))
        if args.max_silver > 0:
            unlabeled = unlabeled[: args.max_silver]
        print(f"Distilling {len(unlabeled)} unlabeled sentences (min_conf={args.min_conf})...")
        pred_tags, pred_confs = predict_hf_teacher(
            model, tokenizer, unlabeled, id2tag, args.eval_batch_size, device, args.max_len
        )
        silver = []
        for rec, tags, conf in zip(unlabeled, pred_tags, pred_confs):
            if conf < args.min_conf:
                continue
            out_rec = dict(rec)
            out_rec["tags"] = tags
            out_rec["weight"] = round(float(conf), 4)
            silver.append(out_rec)
        save_jsonl(silver, Path(args.silver_out))
        print(
            f"Kept {len(silver)}/{len(unlabeled)} high-confidence silver sentences -> {args.silver_out}"
        )


if __name__ == "__main__":
    main()
