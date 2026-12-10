#!/usr/bin/env python3
"""
Gemini Batch API tree auditor, surgical JSON patcher, and calibration runner for
Zemberek Turkish UD dependency salvage (UD_Turkish-BOUN).

Supports:
  - --mode full      : Audit grouped Zemberek trees; emit ACCEPT / PATCH (<=2 edits) / REJECT.
  - --mode tiebreak  : Frugal A/B single-token tie-breaker (--group-size 20, thinkingLevel LOW).
  - --calibrate      : Score against gold boun_dev.aligned.conllu and check all 4 Go/No-Go gates.
  - --sync           : Use synchronous :generateContent instead of Batch API (handy for small calibration).
  - --dry-run        : Preview prompt, static prefix token estimate, and request count with $0 API spend.
"""

import argparse
import copy
import json
import os
import re
import subprocess
import time
from collections import Counter
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Set, Tuple

try:
    import requests
except ImportError:
    requests = None

# Exact 47-label UD_Turkish-BOUN vocabulary matching dep_boun_medium_int8.bin.gz.
BOUN_DEPRELS: frozenset = frozenset({
    "root", "punct", "nmod:poss", "obl", "nsubj", "obj", "conj", "amod", "det",
    "advmod", "nmod", "acl", "cop", "advcl", "cc", "case", "compound", "flat",
    "advmod:emph", "nummod", "ccomp", "compound:lvc", "dep:der", "discourse",
    "csubj", "aux", "compound:redup", "obl:tmod", "xcomp", "discourse:q",
    "parataxis", "iobj", "mark", "nmod:part", "appos", "cc:preconj", "vocative",
    "nmod:tmod", "list", "fixed", "orphan", "nsubj:outer", "dislocated", "dep",
    "flat:name", "csubj:outer", "aux:q",
})

FUNCTION_ROOT_UPOS: frozenset = frozenset({"ADP", "CCONJ"})
COPULA_AUX_LEMMAS: frozenset = frozenset({"i", "y"})

API_BASE = "https://generativelanguage.googleapis.com/v1beta"
MAX_OUTPUT_TOKENS = 65536
RETRYABLE_HTTP = frozenset({429, 500, 502, 503, 504})
FAILED_STATES = frozenset({"BATCH_STATE_FAILED", "BATCH_STATE_CANCELLED", "BATCH_STATE_EXPIRED"})
TERMINAL_STATES = FAILED_STATES | {"BATCH_STATE_SUCCEEDED"}
USAGE_KEYS = (
    "promptTokenCount",
    "candidatesTokenCount",
    "thoughtsTokenCount",
    "cachedContentTokenCount",
    "totalTokenCount",
)
SAFETY_SETTINGS = [
    {"category": c, "threshold": "BLOCK_NONE"}
    for c in (
        "HARM_CATEGORY_HARASSMENT",
        "HARM_CATEGORY_HATE_SPEECH",
        "HARM_CATEGORY_SEXUALLY_EXPLICIT",
        "HARM_CATEGORY_DANGEROUS_CONTENT",
    )
]
MAX_SUBMIT_FAILURES = 5
MAX_BATCH_RETRIES = 2

# Calibration Go/No-Go gate thresholds (Section 6).
GATE_SALVAGE_RATE_PCT = 35.0
GATE_CONTENT_LAS_PCT = 93.0
GATE_NET_PATCH_DELTA = 8.0
GATE_FALSE_DAMAGE_PCT = 8.0

FULL_MODE_OUTPUT_SPEC = """
GROUPED INPUT / OUTPUT:
- Audit each independent sentence ([S0], [S1], ...) strictly in isolation using ONLY its own context.
- Return ONLY valid JSON mapping every sentence label ("S0", "S1", ...) to an audit object:
  {"S0": {"verdict": "ACCEPT", "patches": []}, "S1": {"verdict": "PATCH", "patches": [{"id": 2, "head": 7, "deprel": "obj"}]}, "S2": {"verdict": "REJECT", "patches": []}}
- Allowed verdicts: "ACCEPT" (0 edits), "PATCH" (1 or 2 edits only), "REJECT" (>2 edits needed or broken tree/morphology).
- Allowed deprels (UD_Turkish-BOUN): """ + ", ".join(sorted(BOUN_DEPRELS))

TIEBREAK_MODE_OUTPUT_SPEC = """
GROUPED A/B TIE-BREAKER INPUT / OUTPUT:
- Each independent item ([S0], [S1], ...) shows an agreed sentence context and ONE disputed content token with two concrete options [A] and [B].
- Choose "A" or "B" strictly under the UD_Turkish-BOUN rules above, or "REJECT" if neither option is valid or the surrounding tree is broken.
- Return ONLY valid JSON mapping every label to "A", "B", or "REJECT":
  {"S0": "A", "S1": "B", "S2": "REJECT"}"""


class GeminiApiError(RuntimeError):
    def __init__(self, message: str, retryable: bool = False) -> None:
        super().__init__(message)
        self.retryable = retryable


@dataclass(frozen=True)
class RunConfig:
    repo_root: Path
    output_dir: Path
    model: str
    api_key: str
    mode: str = "full"
    thinking_level: Optional[str] = "MEDIUM"
    thinking_budget: Optional[int] = None
    group_size: int = 10
    batch_size: int = 250
    max_active_batches: int = 2
    poll_interval: int = 15
    max_edits: int = 2
    static_ref_count: int = 24
    dynamic_fewshots: int = 0
    limit: int = 0
    min_conf: float = 0.0
    dry_run: bool = False
    sync: bool = False
    rubric_path: Optional[Path] = None
    fewshot_bank: Optional[Path] = None

    def generation_config(self) -> Dict[str, Any]:
        cfg: Dict[str, Any] = {
            "temperature": 0.0,
            "responseMimeType": "application/json",
            "maxOutputTokens": MAX_OUTPUT_TOKENS,
        }
        if self.thinking_level:
            cfg["thinkingConfig"] = {"thinkingLevel": self.thinking_level}
        elif self.thinking_budget is not None and self.thinking_budget >= 0:
            cfg["thinkingConfig"] = {"thinkingBudget": self.thinking_budget}
        return cfg


def load_env(path: Path) -> None:
    if not path.is_file():
        return
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if line and not line.startswith("#") and "=" in line:
            k, v = line.split("=", 1)
            os.environ.setdefault(k.strip(), v.strip().strip("'\""))


def _atomic_write(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    tmp.write_text(text, encoding="utf-8")
    os.replace(tmp, path)


# ---------------------------------------------------------------------------
# CoNLL-U I/O (stdlib-only, preserves MWT spans & misc columns)
# ---------------------------------------------------------------------------

def read_conllu(path: Path) -> List[Dict[str, Any]]:
    sentences: List[Dict[str, Any]] = []
    sent_id: Optional[str] = None
    text: Optional[str] = None
    mwt_spans: List[Dict[str, Any]] = []
    tokens: List[Dict[str, Any]] = []

    def _flush() -> None:
        nonlocal sent_id, text, mwt_spans, tokens
        if tokens:
            sentences.append({
                "sentence_id": sent_id or f"s{len(sentences) + 1:04d}",
                "text": text or " ".join(t["form"] for t in tokens),
                "mwt_spans": mwt_spans,
                "tokens": tokens,
            })
            sent_id, text, mwt_spans, tokens = None, None, [], []

    with open(path, "r", encoding="utf-8") as f:
        for raw in f:
            line = raw.rstrip("\r\n")
            if not line.strip():
                _flush()
                continue
            if line.startswith("#"):
                if line.startswith("# sent_id ="):
                    sent_id = line[len("# sent_id ="):].strip()
                elif line.startswith("# text ="):
                    text = line[len("# text ="):].strip()
                continue
            cols = line.split("\t")
            if len(cols) != 10:
                continue
            id_col = cols[0]
            if "." in id_col:
                continue
            if "-" in id_col:
                a, b = id_col.split("-", 1)
                mwt_spans.append({
                    "start_id": int(a),
                    "end_id": int(b),
                    "form": cols[1],
                    "misc": cols[9],
                })
                continue
            head = -1 if cols[6] == "_" else int(cols[6])
            tokens.append({
                "id": int(id_col),
                "form": cols[1],
                "lemma": cols[2],
                "upos": cols[3],
                "xpos": cols[4],
                "feats": cols[5],
                "head": head,
                "deprel": cols[7],
                "deps": cols[8],
                "misc": cols[9],
            })
    _flush()
    return sentences


def write_platinum_conllu(path: Path, records: Sequence[Dict[str, Any]]) -> int:
    """Writes kept (ACCEPT/PATCH/TIEBREAK) records to standard 10-column CoNLL-U v2."""
    blocks: List[str] = []
    for rec in records:
        verdict = rec.get("verdict")
        if verdict not in ("ACCEPT", "PATCH", "TIEBREAK"):
            continue
        lines = [
            f"# sent_id = {rec['sentence_id']}",
            f"# text = {rec['text']}",
            f"# salvage_verdict = {verdict}",
        ]
        mwt_by_start = {int(s["start_id"]): s for s in rec.get("mwt_spans", [])}
        for tok in rec["tokens"]:
            tid = int(tok["id"])
            if tid in mwt_by_start:
                sp = mwt_by_start[tid]
                lines.append(
                    f"{sp['start_id']}-{sp['end_id']}\t{sp['form']}\t_\t_\t_\t_\t_\t_\t_\t{sp.get('misc', '_')}"
                )
            lines.append("\t".join((
                str(tid),
                tok["form"],
                tok["lemma"],
                tok["upos"],
                tok.get("xpos", "_"),
                tok.get("feats", "_"),
                str(tok["head"]),
                tok["deprel"],
                tok.get("deps", "_"),
                tok.get("misc", "_"),
            )))
        blocks.append("\n".join(lines) + "\n")
    _atomic_write(path, "\n".join(blocks))
    return len(blocks)


# ---------------------------------------------------------------------------
# Static >=4,096-token reference bank & prompt formatting (Sections 5 & 8)
# ---------------------------------------------------------------------------

_REF_TARGET_SIGNATURES = (
    "deprel:compound:lvc", "deprel:cop", "deprel:nmod:poss", "deprel:acl",
    "deprel:advcl", "deprel:ccomp", "deprel:case", "deprel:conj", "deprel:cc",
    "deprel:advmod:emph", "deprel:aux:q", "deprel:discourse:q", "deprel:flat",
    "deprel:obl:tmod", "deprel:csubj", "deprel:xcomp", "deprel:aux",
    "deprel:parataxis", "deprel:appos", "deprel:compound:redup",
    "deprel:nmod:part", "deprel:nummod", "phenom:mwt", "phenom:existential",
)


def _tree_signatures(sent: Dict[str, Any]) -> Set[str]:
    sigs: Set[str] = set()
    if sent.get("mwt_spans"):
        sigs.add("phenom:mwt")
    for t in sent["tokens"]:
        sigs.add(f"deprel:{t['deprel']}")
        if t.get("lemma", "").lower() in ("var", "yok", "değil"):
            sigs.add("phenom:existential")
    return sigs


def select_static_reference_trees(
    bank: Sequence[Dict[str, Any]], count: int = 24
) -> List[Dict[str, Any]]:
    """Deterministically selects diverse 6-16 token gold BOUN trees for the cached system prefix."""
    eligible = [s for s in bank if 6 <= len(s["tokens"]) <= 16]
    if not eligible or count <= 0:
        return []
    sig_list = [_tree_signatures(s) for s in eligible]
    covered: Set[str] = set()
    chosen_idx: List[int] = []
    used: Set[int] = set()

    for _ in range(min(count, len(eligible))):
        best_i = -1
        best_score = (-1, -1, -1)
        for i, sigs in enumerate(sig_list):
            if i in used:
                continue
            new_targets = sum(1 for t in _REF_TARGET_SIGNATURES if t in sigs and t not in covered)
            new_any = len(sigs - covered)
            # Prefer mid-length trees (10-14 tokens) so 24 trees comfortably exceed 4,096 tokens.
            tok_len = len(eligible[i]["tokens"])
            len_bonus = 1 if 10 <= tok_len <= 15 else 0
            score = (new_targets, new_any, len_bonus)
            if score > best_score:
                best_score = score
                best_i = i
        if best_i < 0:
            break
        used.add(best_i)
        chosen_idx.append(best_i)
        covered.update(sig_list[best_i])
    return [eligible[i] for i in chosen_idx]


def format_tree_lines(sent: Dict[str, Any], header: str = "Gold Tree (0 = <ROOT>):") -> str:
    tokens = sent["tokens"]
    form_by_id = {int(t["id"]): t["form"] for t in tokens}
    lines: List[str] = []
    mwts = sent.get("mwt_spans") or []
    if mwts:
        mwt_desc = ", ".join(f"{s['start_id']}-{s['end_id']}={s['form']}" for s in mwts)
        lines.append(f"MWT splits: {mwt_desc}")
    lines.append(header)
    for t in tokens:
        tid = int(t["id"])
        head = int(t["head"])
        head_form = "<ROOT>" if head == 0 else form_by_id.get(head, "?")
        morph = f"[{t['lemma']} | {t['upos']} | {t.get('feats', '_')}]"
        edge = f"--{t['deprel']}--> #{head} {head_form}"
        lines.append(f"  #{tid} {t['form']} {morph}  {edge}")
    return "\n".join(lines)


def build_system_instruction(
    rubric_text: str,
    mode: str,
    static_refs: Sequence[Dict[str, Any]],
) -> str:
    parts = [rubric_text.strip()]
    if static_refs:
        ref_blocks = [
            f"[REF{i}] Text: \"{s['text']}\"\n{format_tree_lines(s)}"
            for i, s in enumerate(static_refs)
        ]
        parts.append(
            "CANONICAL UD_TURKISH-BOUN REFERENCE EXAMPLES (gold trees):\n\n"
            + "\n\n".join(ref_blocks)
        )
    parts.append((TIEBREAK_MODE_OUTPUT_SPEC if mode == "tiebreak" else FULL_MODE_OUTPUT_SPEC).strip())
    return "\n\n".join(parts)


def select_dynamic_fewshots(
    recs: Sequence[Dict[str, Any]],
    pool: Sequence[Dict[str, Any]],
    k: int,
) -> List[Dict[str, Any]]:
    if k <= 0 or not pool:
        return []
    wanted: Set[str] = set()
    for r in recs:
        for t in r["tokens"]:
            if t.get("uncertain"):
                wanted.add(f"deprel:{t['deprel']}")
                if t.get("alt_deprel"):
                    wanted.add(f"deprel:{t['alt_deprel']}")
        if r.get("mwt_spans"):
            wanted.add("phenom:mwt")
    if not wanted:
        return []
    scored = sorted(
        ((len(wanted & _tree_signatures(s)), i, s) for i, s in enumerate(pool)),
        key=lambda x: (-x[0], x[1]),
    )
    return [s for score, _, s in scored[:k] if score > 0]


def resolve_tiebreak_item(rec: Dict[str, Any]) -> Optional[Dict[str, Any]]:
    """Extracts (disputed_token_id, option_a, option_b) from explicit or single-uncertain records."""
    if rec.get("disputed_token_id") is not None and rec.get("option_a") and rec.get("option_b"):
        return {
            "token_id": int(rec["disputed_token_id"]),
            "option_a": {"head": int(rec["option_a"]["head"]), "deprel": str(rec["option_a"]["deprel"])},
            "option_b": {"head": int(rec["option_b"]["head"]), "deprel": str(rec["option_b"]["deprel"])},
        }
    unc = [
        t for t in rec.get("tokens", [])
        if t.get("uncertain") and t.get("alt_head") is not None and t.get("alt_deprel")
    ]
    if len(unc) == 1:
        t = unc[0]
        return {
            "token_id": int(t["id"]),
            "option_a": {"head": int(t["head"]), "deprel": str(t["deprel"])},
            "option_b": {"head": int(t["alt_head"]), "deprel": str(t["alt_deprel"])},
        }
    return None


def format_grouped_user_prompt(
    recs: Sequence[Dict[str, Any]],
    mode: str,
    dynamic_refs: Sequence[Dict[str, Any]] = (),
) -> str:
    blocks: List[str] = []
    if dynamic_refs:
        dyn = "\n\n".join(
            f"[EX{i}] Text: \"{s['text']}\"\n{format_tree_lines(s)}"
            for i, s in enumerate(dynamic_refs)
        )
        blocks.append("ADDITIONAL MATCHED EXAMPLES:\n" + dyn)

    for i, rec in enumerate(recs):
        if mode == "tiebreak":
            tb = resolve_tiebreak_item(rec)
            if tb is None:
                raise ValueError(f"Record {rec.get('sentence_id')} is not a valid single-token tie-break item.")
            tokens = rec["tokens"]
            tok_by_id = {int(t["id"]): t for t in tokens}
            tid = tb["token_id"]
            dtok = tok_by_id[tid]
            oa, ob = tb["option_a"], tb["option_b"]
            form_of = lambda h: "<ROOT>" if h == 0 else tok_by_id.get(h, {}).get("form", "?")
            ctx_lines = [
                f"[S{i}] Text: \"{rec['text']}\"",
                format_tree_lines(rec, header="Agreed Context Tree (0 = <ROOT>):"),
                f"  Disputed token #{tid} '{dtok['form']}' [{dtok['lemma']} | {dtok['upos']} | {dtok.get('feats', '_')}]:",
                f"    [A] head=#{oa['head']} '{form_of(oa['head'])}', deprel='{oa['deprel']}'",
                f"    [B] head=#{ob['head']} '{form_of(ob['head'])}', deprel='{ob['deprel']}'",
            ]
            blocks.append("\n".join(ctx_lines))
        else:
            blocks.append(
                f"[S{i}] Text: \"{rec['text']}\"\n{format_tree_lines(rec, header='Proposed Tree (0 = <ROOT>):')}"
            )
    return "\n\n".join(blocks)


# ---------------------------------------------------------------------------
# Seven Deterministic Post-LLM Graph & UD Invariant Validators (Section 7.1)
# ---------------------------------------------------------------------------

def count_crossing_arcs(heads_by_id: Dict[int, int]) -> int:
    """Counts unordered pairs of non-root arcs whose spans strictly cross."""
    arcs: List[Tuple[int, int]] = []
    for dep, head in heads_by_id.items():
        if head > 0:
            arcs.append((dep, head) if dep < head else (head, dep))
    crossings = 0
    m = len(arcs)
    for i in range(m):
        a1, b1 = arcs[i]
        for j in range(i + 1, m):
            a2, b2 = arcs[j]
            if (a1 < a2 < b1 < b2) or (a2 < a1 < b2 < b1):
                crossings += 1
    return crossings


def _reject_result(rec: Dict[str, Any], reason: str) -> Dict[str, Any]:
    return {
        "verdict": "REJECT",
        "reject_reason": reason,
        "applied_patches": [],
        "tokens": copy.deepcopy(rec["tokens"]),
    }


def validate_and_apply_patches(
    rec: Dict[str, Any],
    verdict: str,
    patches: Sequence[Dict[str, Any]],
    max_edits: int = 2,
) -> Dict[str, Any]:
    """Applies patches and enforces all 7 UD_Turkish-BOUN / DAG invariants.

    Any violation automatically downgrades the sentence to REJECT with a diagnostic reason.
    """
    orig_tokens = rec["tokens"]
    n = len(orig_tokens)
    mwt_spans = rec.get("mwt_spans") or []
    verdict_u = (verdict or "").strip().upper()
    _reject = lambda reason: _reject_result(rec, reason)

    if verdict_u == "REJECT":
        return _reject("llm_reject")
    if verdict_u not in ("ACCEPT", "PATCH", "TIEBREAK"):
        return _reject(f"invalid_verdict:{verdict_u}")

    # Validator 1 & 2: edit cap, schema, index bounds, no self-loops, unique IDs
    if verdict_u == "ACCEPT" and patches:
        return _reject("accept_with_patches")

    orig_by_id = {int(t["id"]): t for t in orig_tokens}
    if len(orig_by_id) != n or any(i not in orig_by_id for i in range(1, n + 1)):
        return _reject("non_contiguous_token_ids")

    seen_ids: Set[int] = set()
    effective_patches: List[Dict[str, Any]] = []
    for p in patches:
        if not isinstance(p, dict) or isinstance(p.get("id"), bool) or isinstance(p.get("head"), bool):
            return _reject("malformed_patch")
        try:
            pid = int(p["id"])
            phead = int(p["head"])
            prel = str(p["deprel"]).strip()
        except (KeyError, ValueError, TypeError):
            return _reject("malformed_patch")
        if pid < 1 or pid > n or phead < 0 or phead > n:
            return _reject("index_out_of_bounds")
        if pid == phead:
            return _reject("self_loop")
        if pid in seen_ids:
            return _reject("duplicate_patch_id")
        seen_ids.add(pid)
        orig_t = orig_by_id[pid]
        if int(orig_t["head"]) == phead and orig_t["deprel"] == prel:
            continue  # no-op edit
        effective_patches.append({"id": pid, "head": phead, "deprel": prel})

    edit_limit = 1 if verdict_u == "TIEBREAK" else max_edits
    if len(effective_patches) > edit_limit:
        return _reject("edit_cap_exceeded")
    if verdict_u == "PATCH" and not effective_patches:
        verdict_u = "ACCEPT"

    # Mutate ONLY head & deprel on deep copy (morphology/MWTs remain immutable)
    new_tokens = copy.deepcopy(orig_tokens)
    patch_by_id = {p["id"]: p for p in effective_patches}
    for tok in new_tokens:
        tid = int(tok["id"])
        if tid in patch_by_id:
            tok["head"] = patch_by_id[tid]["head"]
            tok["deprel"] = patch_by_id[tid]["deprel"]

    # Validator 3: BOUN 47-label whitelist, root exclusivity, exact single root
    roots: List[Dict[str, Any]] = []
    heads_by_id: Dict[int, int] = {}
    in_degree: Dict[int, int] = {i: 0 for i in range(1, n + 1)}
    for tok in new_tokens:
        tid = int(tok["id"])
        head = int(tok["head"])
        deprel = tok["deprel"]
        if head < 0 or head > n or head == tid:
            return _reject("invalid_tree_head")
        if deprel not in BOUN_DEPRELS:
            return _reject(f"invalid_deprel:{deprel}")
        if (head == 0) != (deprel == "root"):
            return _reject("root_exclusivity_violation")
        if head == 0:
            roots.append(tok)
        else:
            in_degree[head] += 1
        heads_by_id[tid] = head
    if len(roots) != 1:
        return _reject(f"root_count:{len(roots)}")

    # Validator 4: Spanning-tree acyclicity (DAG walk to 0)
    for start in range(1, n + 1):
        cur = start
        steps = 0
        while cur != 0:
            cur = heads_by_id[cur]
            steps += 1
            if steps > n:
                return _reject("cycle_detected")

    # Validator 5: Punctuation leaf & function-root invariant
    mwt_non_start_ids: Set[int] = set()
    for sp in mwt_spans:
        for k in range(int(sp["start_id"]) + 1, int(sp["end_id"]) + 1):
            mwt_non_start_ids.add(k)

    for tok in new_tokens:
        tid = int(tok["id"])
        if tok["upos"] == "PUNCT":
            if tok["deprel"] != "punct" or int(tok["head"]) == 0 or in_degree[tid] > 0:
                return _reject("punct_leaf_violation")

    root_tok = roots[0]
    root_id = int(root_tok["id"])
    root_upos = root_tok["upos"]
    if root_upos in FUNCTION_ROOT_UPOS:
        return _reject(f"function_root:{root_upos}")
    if root_upos == "AUX":
        root_lemma = root_tok.get("lemma", "").lower()
        orig_root_deprel = orig_by_id[root_id]["deprel"]
        if root_lemma in COPULA_AUX_LEMMAS or root_id in mwt_non_start_ids or orig_root_deprel == "cop":
            return _reject("copula_aux_root")

    # Validator 6: Split-MWT internal sanity (host cannot point to its own bound AUX copula)
    new_by_id = {int(t["id"]): t for t in new_tokens}
    for sp in mwt_spans:
        s_id, e_id = int(sp["start_id"]), int(sp["end_id"])
        if e_id in new_by_id and new_by_id[e_id]["upos"] == "AUX":
            for k in range(s_id, e_id):
                if heads_by_id.get(k) == e_id:
                    return _reject("mwt_host_points_to_copula")

    # Validator 7: Crossing-arc explosion guard on <= 16-token patched sentences
    if n <= 16 and effective_patches:
        orig_heads = {int(t["id"]): int(t["head"]) for t in orig_tokens}
        if count_crossing_arcs(heads_by_id) - count_crossing_arcs(orig_heads) >= 3:
            return _reject("crossing_arc_explosion")

    return {
        "verdict": verdict_u,
        "reject_reason": None,
        "applied_patches": effective_patches,
        "tokens": new_tokens,
    }


# ---------------------------------------------------------------------------
# Gemini REST JSON Parsing & HTTP Helpers
# ---------------------------------------------------------------------------

def _extract_json_dict(text: Optional[str]) -> Optional[Dict[str, Any]]:
    if not text:
        return None
    cleaned = re.sub(r"\s*```$", "", re.sub(r"^```(?:json)?\s*", "", text.strip())).strip()
    try:
        data = json.loads(cleaned)
    except ValueError:
        m = re.search(r"(\{.*\})", cleaned, re.DOTALL)
        if not m:
            return None
        try:
            data = json.loads(m.group(1))
        except ValueError:
            return None
    return data if isinstance(data, dict) else None


def parse_grouped_response(text: Optional[str], expected_count: int, mode: str) -> Dict[int, Any]:
    data = _extract_json_dict(text)
    if not data:
        return {}
    if expected_count == 1 and mode == "full" and "verdict" in data:
        return {0: data}
    out: Dict[int, Any] = {}
    for k, v in data.items():
        kc = str(k).strip().strip("[]").strip()
        if kc.upper().startswith("S"):
            kc = kc[1:]
        try:
            idx = int(kc)
        except ValueError:
            continue
        if 0 <= idx < expected_count:
            out[idx] = v
    return out


def _extract_text(resp_obj: Dict[str, Any]) -> str:
    cands = resp_obj.get("candidates", [])
    if not cands:
        return ""
    for part in reversed(cands[0].get("content", {}).get("parts", [])):
        if "text" in part and not part.get("thought", False):
            return part["text"]
    return ""


def _request_json(
    method: str,
    url: str,
    api_key: str,
    label: str,
    payload: Optional[Dict[str, Any]] = None,
    timeout: int = 180,
    max_retries: int = 5,
) -> Dict[str, Any]:
    if requests is None:
        raise RuntimeError("Install 'requests' to call the Gemini API (pip install -r training/dependency/requirements.txt).")
    headers = {"x-goog-api-key": api_key}
    for attempt in range(max_retries):
        try:
            resp = requests.request(method, url, headers=headers, json=payload, timeout=timeout)
            if resp.status_code == 200:
                return resp.json()
            if resp.status_code in RETRYABLE_HTTP:
                wait_s = (2 ** attempt) * 2.0 + 1.0
                print(f"    [HTTP {resp.status_code}] Transient error ({label}); retrying in {wait_s:.1f}s...")
                time.sleep(wait_s)
                continue
            raise GeminiApiError(f"{label} failed (HTTP {resp.status_code}): {resp.text}", retryable=False)
        except (requests.exceptions.RequestException, ValueError) as e:
            if attempt == max_retries - 1:
                raise GeminiApiError(f"{label} failed after {max_retries} attempts: {e}", retryable=True) from e
            wait_s = (2 ** attempt) * 2.0 + 1.0
            print(f"    [NET WARN] {label} ({e}); retrying in {wait_s:.1f}s...")
            time.sleep(wait_s)
    raise GeminiApiError(f"Exceeded max retries for {label}.", retryable=True)


def _apply_raw_item(rec: Dict[str, Any], raw_val: Any, mode: str, max_edits: int) -> Dict[str, Any]:
    if raw_val is None:
        return _reject_result(rec, "missing_or_malformed_response")
    if mode == "tiebreak":
        choice = raw_val.get("choice", "") if isinstance(raw_val, dict) else str(raw_val)
        choice = choice.strip().upper()
        if choice == "REJECT":
            return _reject_result(rec, "llm_reject")
        tb = resolve_tiebreak_item(rec)
        if tb is None:
            return _reject_result(rec, "not_tiebreak_item")
        if choice == "A":
            return validate_and_apply_patches(rec, "TIEBREAK", [{"id": tb["token_id"], **tb["option_a"]}], max_edits=1)
        if choice == "B":
            return validate_and_apply_patches(rec, "TIEBREAK", [{"id": tb["token_id"], **tb["option_b"]}], max_edits=1)
        return _reject_result(rec, "missing_or_malformed_response")

    if not isinstance(raw_val, dict) or "verdict" not in raw_val:
        return _reject_result(rec, "missing_or_malformed_response")
    verdict = str(raw_val.get("verdict", ""))
    patches = raw_val.get("patches", [])
    if not isinstance(patches, list):
        return _reject_result(rec, "missing_or_malformed_response")
    return validate_and_apply_patches(rec, verdict, patches, max_edits=max_edits)


# ---------------------------------------------------------------------------
# Phase 4 Calibration Scoring (Section 6)
# ---------------------------------------------------------------------------

def score_calibration(
    orig_records: Sequence[Dict[str, Any]],
    salvaged_records: Sequence[Dict[str, Any]],
    gold_sentences: Sequence[Dict[str, Any]],
) -> Dict[str, Any]:
    """Computes the 4 Phase-4 calibration Go/No-Go metrics against aligned gold boun_dev."""
    gold_by_id = {g["sentence_id"]: g for g in gold_sentences}
    gold_by_text = {g["text"]: g for g in gold_sentences}
    orig_by_id = {r["sentence_id"]: r for r in orig_records}

    verdicts = Counter()
    reject_reasons = Counter()
    confusions = Counter()

    total_matched = 0
    kept_sents = 0

    raw_content_toks = raw_content_las = 0
    kept_content_toks = kept_content_las = kept_content_uas = 0
    kept_all_toks = kept_all_las = kept_all_uas = 0
    patch_content_toks = patch_before_las = patch_after_las = 0
    applied_edits = 0
    false_damage = 0

    usage_totals = {k: 0 for k in USAGE_KEYS}

    for rec in salvaged_records:
        sid = rec["sentence_id"]
        gold = gold_by_id.get(sid) or gold_by_text.get(rec["text"])
        orig = orig_by_id.get(sid)
        if not gold or not orig or len(gold["tokens"]) != len(rec["tokens"]):
            continue
        total_matched += 1
        for k in USAGE_KEYS:
            usage_totals[k] += int(rec.get("llm_usage", {}).get(k, 0))

        v = rec["verdict"]
        verdicts[v] += 1
        if rec.get("reject_reason"):
            reject_reasons[rec["reject_reason"]] += 1

        g_toks = gold["tokens"]
        o_toks = orig["tokens"]
        p_toks = rec["tokens"]

        for gt, ot in zip(g_toks, o_toks):
            if gt["upos"] != "PUNCT":
                raw_content_toks += 1
                if int(ot["head"]) == int(gt["head"]) and ot["deprel"] == gt["deprel"]:
                    raw_content_las += 1

        if v not in ("ACCEPT", "PATCH", "TIEBREAK"):
            continue
        kept_sents += 1

        is_patched = v in ("PATCH", "TIEBREAK") and bool(rec.get("applied_patches"))
        patched_ids = {int(p["id"]) for p in rec.get("applied_patches", [])}

        for gt, ot, pt in zip(g_toks, o_toks, p_toks):
            tid = int(gt["id"])
            g_h, g_r = int(gt["head"]), gt["deprel"]
            o_h, o_r = int(ot["head"]), ot["deprel"]
            p_h, p_r = int(pt["head"]), pt["deprel"]

            o_ok = (o_h == g_h and o_r == g_r)
            p_h_ok = (p_h == g_h)
            p_ok = (p_h_ok and p_r == g_r)

            kept_all_toks += 1
            kept_all_uas += int(p_h_ok)
            kept_all_las += int(p_ok)

            if gt["upos"] != "PUNCT":
                kept_content_toks += 1
                kept_content_uas += int(p_h_ok)
                kept_content_las += int(p_ok)
                if not p_ok:
                    confusions[f"{g_r} -> {p_r}"] += 1
                if is_patched:
                    patch_content_toks += 1
                    patch_before_las += int(o_ok)
                    patch_after_las += int(p_ok)

            if tid in patched_ids:
                applied_edits += 1
                if o_ok and not p_ok:
                    false_damage += 1

    pct = lambda num, den: round(100.0 * num / den, 2) if den else 0.0
    salvage_rate = pct(kept_sents, total_matched)
    raw_content_las_pct = pct(raw_content_las, raw_content_toks)
    kept_content_las_pct = pct(kept_content_las, kept_content_toks)
    patch_before_pct = pct(patch_before_las, patch_content_toks)
    patch_after_pct = pct(patch_after_las, patch_content_toks)
    net_patch_delta = round(patch_after_pct - patch_before_pct, 2) if patch_content_toks else 0.0
    false_damage_pct = pct(false_damage, applied_edits)

    gates = {
        "salvage_rate_pass": salvage_rate >= GATE_SALVAGE_RATE_PCT,
        "content_las_pass": kept_content_las_pct >= GATE_CONTENT_LAS_PCT,
        "net_patch_delta_pass": (patch_content_toks > 0 and net_patch_delta >= GATE_NET_PATCH_DELTA),
        "false_damage_pass": false_damage_pct <= GATE_FALSE_DAMAGE_PCT,
    }
    return {
        "matched_sentences": total_matched,
        "kept_sentences": kept_sents,
        "verdicts": dict(verdicts),
        "reject_reasons": dict(reject_reasons),
        "salvage_rate_pct": salvage_rate,
        "baseline_content_las_pct": raw_content_las_pct,
        "post_salvage_content_las_pct": kept_content_las_pct,
        "post_salvage_content_uas_pct": pct(kept_content_uas, kept_content_toks),
        "post_salvage_all_las_pct": pct(kept_all_las, kept_all_toks),
        "post_salvage_all_uas_pct": pct(kept_all_uas, kept_all_toks),
        "patch_set_before_las_pct": patch_before_pct,
        "patch_set_after_las_pct": patch_after_pct,
        "net_patch_delta_las": net_patch_delta,
        "applied_edits": applied_edits,
        "false_damage_edits": false_damage,
        "false_damage_rate_pct": false_damage_pct,
        "gates": gates,
        "all_gates_pass": all(gates.values()),
        "top_confusions": confusions.most_common(10),
        "usage": {
            **usage_totals,
            "thoughts_per_sent": round(usage_totals["thoughtsTokenCount"] / max(1, total_matched), 1),
            "cache_hit_pct": pct(usage_totals["cachedContentTokenCount"], usage_totals["promptTokenCount"]),
        },
    }


# ---------------------------------------------------------------------------
# Batch & Sync Execution Engine (Phases 4 & 5)
# ---------------------------------------------------------------------------

def build_request_body(
    chunk: Sequence[Dict[str, Any]],
    sys_text: str,
    cfg: RunConfig,
    dynamic_pool: Sequence[Dict[str, Any]],
) -> Dict[str, Any]:
    dyn = select_dynamic_fewshots(chunk, dynamic_pool, cfg.dynamic_fewshots)
    prompt = format_grouped_user_prompt(chunk, cfg.mode, dyn)
    return {
        "systemInstruction": {"parts": [{"text": sys_text}]},
        "contents": [{"parts": [{"text": prompt}]}],
        "safetySettings": SAFETY_SETTINGS,
        "generationConfig": cfg.generation_config(),
    }


def _write_salvaged_jsonl(
    path: Path, records: Sequence[Dict[str, Any]], completed: Dict[str, Dict[str, Any]]
) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    with open(tmp, "w", encoding="utf-8") as f:
        for r in records:
            sid = r["sentence_id"]
            if sid in completed:
                f.write(json.dumps(completed[sid], ensure_ascii=False) + "\n")
    os.replace(tmp, path)


def _apply_group_response(
    sids: Sequence[str],
    resp_obj: Dict[str, Any],
    lookup: Dict[str, Dict[str, Any]],
    completed: Dict[str, Dict[str, Any]],
    completed_ids: Set[str],
    registry: Dict[str, Any],
    cfg: RunConfig,
) -> None:
    text = _extract_text(resp_obj)
    req_usage = resp_obj.get("usageMetadata", {})
    parsed_group = parse_grouped_response(text, len(sids), cfg.mode)

    for g_idx, sid in enumerate(sids):
        orig = lookup.get(sid)
        if not orig:
            continue
        raw_val = parsed_group.get(g_idx)
        res = _apply_raw_item(orig, raw_val, cfg.mode, cfg.max_edits)
        out_rec = copy.deepcopy(orig)
        out_rec["tokens"] = res["tokens"]
        out_rec["verdict"] = res["verdict"]
        out_rec["reject_reason"] = res["reject_reason"]
        out_rec["applied_patches"] = res["applied_patches"]
        out_rec["salvage_model"] = cfg.model
        out_rec["salvage_mode"] = cfg.mode
        if g_idx == 0 and req_usage:
            out_rec["llm_usage"] = dict(req_usage)
        completed[sid] = out_rec
        if sid not in completed_ids:
            completed_ids.add(sid)
            registry["completed_sentence_ids"].append(sid)


def process_candidates_file(
    cand_path: Path,
    sys_text: str,
    dynamic_pool: Sequence[Dict[str, Any]],
    cfg: RunConfig,
) -> Tuple[List[Dict[str, Any]], List[Dict[str, Any]]]:
    stem = cand_path.stem.replace("_dep_candidates", "")
    registry_path = cfg.output_dir / "registries" / f"{stem}_salvage_registry.json"
    salvaged_path = cfg.output_dir / "salvaged" / f"{stem}_salvaged.jsonl"
    for p in (registry_path, salvaged_path):
        p.parent.mkdir(parents=True, exist_ok=True)

    with open(cand_path, "r", encoding="utf-8") as f:
        records = [json.loads(line) for line in f if line.strip()]
    if cfg.min_conf > 0.0:
        records = [r for r in records if float(r.get("mean_joint_conf", 1.0)) >= cfg.min_conf]
    if cfg.mode == "tiebreak":
        records = [r for r in records if resolve_tiebreak_item(r) is not None]
    if cfg.limit > 0:
        records = records[:cfg.limit]

    print(f"\n=== CANDIDATES: {cand_path.name} ({len(records):,} sents, mode={cfg.mode}) ===")
    if cfg.dry_run:
        g = max(1, cfg.group_size)
        prompts = [
            format_grouped_user_prompt(
                records[i:i + g], cfg.mode,
                select_dynamic_fewshots(records[i:i + g], dynamic_pool, cfg.dynamic_fewshots),
            )
            for i in range(0, len(records), g)
        ]
        est_sys_toks = len(sys_text) // 4
        if prompts:
            print("  [DRY-RUN] Sample user turn:\n  " + "-" * 60)
            print("\n".join(f"  {ln}" for ln in prompts[0].splitlines()[:45]))
            print("  " + "-" * 60)
        cache_note = "OK (>=4096)" if est_sys_toks >= 4096 else "WARN (<4096, pass --fewshot-bank for implicit caching)"
        print(
            f"  [DRY-RUN] model={cfg.model} mode={cfg.mode} level={cfg.thinking_level or '-'} "
            f"| group={g} -> {len(prompts):,} reqs | sys={len(sys_text):,} chars (~{est_sys_toks:,} toks, {cache_note}) "
            f"| user={sum(len(pr) for pr in prompts):,} chars"
        )
        return records, []

    if not cfg.api_key:
        raise ValueError("GEMINI_API_KEY or GOOGLE_API_KEY environment variable is required.")

    registry: Dict[str, Any] = {"batches": [], "completed_sentence_ids": []}
    if registry_path.is_file():
        try:
            registry = json.loads(registry_path.read_text(encoding="utf-8"))
        except ValueError:
            pass

    completed: Dict[str, Dict[str, Any]] = {}
    if salvaged_path.is_file():
        with open(salvaged_path, "r", encoding="utf-8") as f:
            for line in f:
                if line.strip():
                    obj = json.loads(line)
                    completed[obj["sentence_id"]] = obj

    completed_ids = set(completed.keys())
    registry["completed_sentence_ids"] = sorted(completed_ids)
    lookup = {r["sentence_id"]: r for r in records}

    enqueued = set(completed_ids)
    for b in registry.get("batches", []):
        if b.get("state") not in TERMINAL_STATES:
            enqueued.update(b.get("sentence_ids", []))
    pending = [(i, r) for i, r in enumerate(records) if r["sentence_id"] not in enqueued]

    g = max(1, cfg.group_size)
    if cfg.sync:
        gen_url = f"{API_BASE}/models/{cfg.model}:generateContent"
        for i in range(0, len(pending), g):
            chunk = [r for _, r in pending[i:i + g]]
            sids = [r["sentence_id"] for r in chunk]
            body = build_request_body(chunk, sys_text, cfg, dynamic_pool)
            resp = _request_json("POST", gen_url, cfg.api_key, f"sync {sids[0]}..{sids[-1]}", body)
            _apply_group_response(sids, resp, lookup, completed, completed_ids, registry, cfg)
            _write_salvaged_jsonl(salvaged_path, records, completed)
            _atomic_write(registry_path, json.dumps(registry, indent=2, ensure_ascii=False))
            print(f"  [SYNC] completed {len(completed_ids)}/{len(records)}")
    else:
        chunks = [
            (pending[i][0], [r for _, r in pending[i:i + cfg.batch_size]])
            for i in range(0, len(pending), cfg.batch_size)
        ]
        submit_url = f"{API_BASE}/models/{cfg.model}:batchGenerateContent"
        retry_counts: Dict[str, int] = {}
        ptr = submit_fails = 0
        while True:
            active = [b for b in registry["batches"] if b.get("state") not in TERMINAL_STATES]
            while len(active) < cfg.max_active_batches and ptr < len(chunks):
                s_idx, chunk_recs = chunks[ptr]
                name = f"{stem}_{s_idx}_{s_idx + len(chunk_recs) - 1}_{int(time.time())}"
                reqs, groups = [], []
                for gi in range(0, len(chunk_recs), g):
                    sub = chunk_recs[gi:gi + g]
                    groups.append([r["sentence_id"] for r in sub])
                    reqs.append({"request": build_request_body(sub, sys_text, cfg, dynamic_pool)})
                payload = {"batch": {"displayName": name, "inputConfig": {"requests": {"requests": reqs}}}}
                print(f"  [SUBMIT] {name} ({len(chunk_recs)} sents, {len(groups)} reqs, model={cfg.model})")
                try:
                    resp = _request_json("POST", submit_url, cfg.api_key, f"submit {name}", payload)
                except GeminiApiError as e:
                    if not e.retryable:
                        raise
                    submit_fails += 1
                    if submit_fails >= MAX_SUBMIT_FAILURES:
                        raise
                    break
                batch_name = resp.get("name")
                if not batch_name:
                    raise GeminiApiError(f"Batch submit for {name} returned no operation name: {resp}")
                submit_fails = 0
                ptr += 1
                entry = {
                    "name": batch_name,
                    "displayName": name,
                    "start_idx": s_idx,
                    "sentence_ids": [r["sentence_id"] for r in chunk_recs],
                    "request_groups": groups,
                    "state": "BATCH_STATE_PENDING",
                    "create_time": time.time(),
                }
                registry["batches"].append(entry)
                active.append(entry)
                _atomic_write(registry_path, json.dumps(registry, indent=2, ensure_ascii=False))
                time.sleep(1.0)

            for entry in active:
                bname = entry["name"]
                try:
                    status = _request_json("GET", f"{API_BASE}/{bname}", cfg.api_key, f"poll {bname}")
                except GeminiApiError as e:
                    if not e.retryable:
                        raise
                    print(f"  [WARN] Poll error for {bname}: {e}")
                    continue
                meta = status.get("metadata", {})
                state = meta.get("state", "UNKNOWN")
                entry["state"] = state
                print(f"  [{time.strftime('%H:%M:%S')}] {entry['displayName']}: {state} {meta.get('batchStats', {})}")
                if state == "BATCH_STATE_SUCCEEDED":
                    inlined = status.get("response", {}).get("inlinedResponses", {}).get("inlinedResponses", [])
                    groups = entry.get("request_groups") or [[sid] for sid in entry["sentence_ids"]]
                    for r_idx, sids in enumerate(groups):
                        resp_obj = inlined[r_idx].get("response", {}) if r_idx < len(inlined) else {}
                        _apply_group_response(sids, resp_obj, lookup, completed, completed_ids, registry, cfg)
                    _write_salvaged_jsonl(salvaged_path, records, completed)
                    _atomic_write(registry_path, json.dumps(registry, indent=2, ensure_ascii=False))
                elif state in FAILED_STATES:
                    requeue = [
                        lookup[sid] for sid in entry.get("sentence_ids", [])
                        if sid not in completed_ids and sid in lookup
                        and retry_counts.setdefault(sid, 0) < MAX_BATCH_RETRIES
                    ]
                    for r in requeue:
                        retry_counts[r["sentence_id"]] += 1
                    if requeue:
                        chunks.append((entry.get("start_idx", 0), requeue))
                    _atomic_write(registry_path, json.dumps(registry, indent=2, ensure_ascii=False))

            if ptr >= len(chunks) and not any(b.get("state") not in TERMINAL_STATES for b in registry["batches"]):
                break
            time.sleep(cfg.poll_interval)

    ordered_done = [completed[r["sentence_id"]] for r in records if r["sentence_id"] in completed]
    return records, ordered_done


def _find_repo_root() -> Path:
    d = Path(__file__).resolve().parent
    try:
        out = subprocess.check_output(
            ["git", "-C", str(d), "rev-parse", "--show-toplevel"],
            stderr=subprocess.DEVNULL, text=True,
        ).strip()
        if out:
            return Path(out)
    except (OSError, subprocess.SubprocessError):
        pass
    return d.parent.parent


def _ensure_dev_candidates(gold_dev: Path, output_dir: Path, repo_root: Path) -> Path:
    cand_dir = output_dir / "candidates"
    cand_dir.mkdir(parents=True, exist_ok=True)
    stem = gold_dev.stem
    cand_path = cand_dir / f"{stem}_dep_candidates.jsonl"
    if cand_path.is_file() and cand_path.stat().st_size > 0:
        return cand_path
    runner = Path(__file__).resolve().parent / "run.sh"
    subprocess.run(
        [str(runner), "candidates", "--conlluInput", str(gold_dev), "--outputDir", str(cand_dir)],
        cwd=str(repo_root), check=True,
    )
    return cand_path


def main() -> None:
    repo_root = _find_repo_root()
    for env_path in (Path(".env"), Path(".env.local"), repo_root / ".env"):
        load_env(env_path)

    p = argparse.ArgumentParser(description="Audit and surgically patch Zemberek dependency trees via Gemini Batch API.")
    p.add_argument("--model", required=True, help="Gemini model ID (required, e.g. gemini-4-neon).")
    p.add_argument("--output-dir", required=True, help="Output directory for registries, JSONL, and platinum_salvaged.conllu.")
    p.add_argument("--mode", choices=["full", "tiebreak"], default="full",
                   help="full = tree ACCEPT/PATCH/REJECT (Sec 5-7); tiebreak = A/B single-token split (Sec 8).")
    p.add_argument("--candidates-file", default=None, help="Single *_dep_candidates.jsonl input file.")
    p.add_argument("--candidates-dir", default=None, help="Directory containing *_dep_candidates.jsonl files.")
    p.add_argument("--calibrate", action="store_true", help="Run Phase 4 calibration against --gold-dev.")
    p.add_argument("--gold-dev", default=None, help="Aligned gold boun_dev.aligned.conllu (required with --calibrate).")
    p.add_argument("--fewshot-bank", default=None, help="Aligned gold boun_train.aligned.conllu for static >=4k-token prefix.")
    p.add_argument("--rubric", default=str(Path(__file__).resolve().parent / "boun_rubric.txt"),
                   help="Path to BOUN system rubric prompt file.")
    p.add_argument("--static-ref-count", type=int, default=24, help="Static gold trees in systemInstruction (default: 24).")
    p.add_argument("--dynamic-fewshots", type=int, default=0, help="Optional dynamic few-shots appended to user turn (default: 0).")
    p.add_argument("--thinking-level", type=str.upper, choices=["LOW", "MEDIUM", "HIGH", "XHIGH"], default=None,
                   help="Gemini thinkingLevel (default: LOW for tiebreak, MEDIUM for full).")
    p.add_argument("--thinking-budget", type=int, default=None, help="Numeric thinkingBudget (alternative to --thinking-level).")
    p.add_argument("--group-size", type=int, default=None, help="Items per request (default: 20 for tiebreak, 10 for full).")
    p.add_argument("--batch-size", type=int, default=250, help="Items per Batch API job (default: 250).")
    p.add_argument("--max-active-batches", type=int, default=2, help="Max concurrent Batch API jobs (default: 2).")
    p.add_argument("--poll-interval", type=int, default=15, help="Seconds between batch status polls.")
    p.add_argument("--max-edits", type=int, default=2, help="Strict edit cap for PATCH verdicts (default: 2).")
    p.add_argument("--min-conf", type=float, default=0.0, help="Minimum mean_joint_conf filter on loaded candidates (default: 0.0).")
    p.add_argument("--limit", type=int, default=0, help="Max candidate items per file (0 = all).")
    p.add_argument("--sync", action="store_true", help="Use synchronous :generateContent instead of Batch API.")
    p.add_argument("--dry-run", action="store_true", help="Preview sample prompt and token/request estimates without API calls.")
    args = p.parse_args()

    if args.calibrate and not args.gold_dev:
        p.error("--gold-dev is required with --calibrate.")
    if not args.calibrate and not args.candidates_file and not args.candidates_dir:
        p.error("Specify --candidates-file, --candidates-dir, or --calibrate --gold-dev.")
    if args.thinking_level is not None and args.thinking_budget is not None:
        p.error("Specify at most one of --thinking-level or --thinking-budget.")

    default_level = "LOW" if args.mode == "tiebreak" else "MEDIUM"
    thinking_level = args.thinking_level or (default_level if args.thinking_budget is None else None)
    group_size = args.group_size if args.group_size is not None else (20 if args.mode == "tiebreak" else 10)
    if group_size < 1 or args.batch_size < 1 or args.max_active_batches < 1:
        p.error("--group-size, --batch-size, and --max-active-batches must be >= 1.")
    if args.max_edits < 0 or args.static_ref_count < 0 or args.dynamic_fewshots < 0:
        p.error("--max-edits, --static-ref-count, and --dynamic-fewshots must be >= 0.")
    api_key = (os.environ.get("GEMINI_API_KEY") or os.environ.get("GOOGLE_API_KEY") or "").strip().strip("'\"")

    out_dir = Path(args.output_dir).expanduser()
    out_dir.mkdir(parents=True, exist_ok=True)
    cfg = RunConfig(
        repo_root=repo_root,
        output_dir=out_dir,
        model=args.model,
        api_key=api_key,
        mode=args.mode,
        thinking_level=thinking_level,
        thinking_budget=args.thinking_budget,
        group_size=group_size,
        batch_size=args.batch_size,
        max_active_batches=args.max_active_batches,
        poll_interval=args.poll_interval,
        max_edits=args.max_edits,
        static_ref_count=args.static_ref_count,
        dynamic_fewshots=args.dynamic_fewshots,
        limit=args.limit,
        min_conf=args.min_conf,
        dry_run=args.dry_run,
        sync=args.sync,
        rubric_path=Path(args.rubric).expanduser(),
        fewshot_bank=Path(args.fewshot_bank).expanduser() if args.fewshot_bank else None,
    )

    rubric_text = cfg.rubric_path.read_text(encoding="utf-8")
    static_refs: List[Dict[str, Any]] = []
    dynamic_pool: List[Dict[str, Any]] = []
    if cfg.fewshot_bank:
        bank = read_conllu(cfg.fewshot_bank)
        static_refs = select_static_reference_trees(bank, cfg.static_ref_count)
        static_ids = {s["sentence_id"] for s in static_refs}
        dynamic_pool = [s for s in bank if s["sentence_id"] not in static_ids and 6 <= len(s["tokens"]) <= 16]
    sys_text = build_system_instruction(rubric_text, cfg.mode, static_refs)

    cand_files: List[Path] = []
    if args.candidates_file:
        cand_files.append(Path(args.candidates_file).expanduser())
    elif args.candidates_dir:
        cand_dir = Path(args.candidates_dir).expanduser()
        cand_files = sorted(cand_dir.rglob("*_dep_candidates.jsonl"))
    elif args.calibrate:
        cand_files.append(_ensure_dev_candidates(Path(args.gold_dev).expanduser(), out_dir, repo_root))

    if not cand_files:
        raise FileNotFoundError("No *_dep_candidates.jsonl files found.")

    all_orig: List[Dict[str, Any]] = []
    all_salvaged: List[Dict[str, Any]] = []
    for cf in cand_files:
        orig, done = process_candidates_file(cf, sys_text, dynamic_pool, cfg)
        all_orig.extend(orig)
        all_salvaged.extend(done)

    if cfg.dry_run:
        return

    platinum_path = out_dir / "platinum_salvaged.conllu"
    kept_n = write_platinum_conllu(platinum_path, all_salvaged)
    print(f"\n[EXPORT] Wrote {kept_n:,}/{len(all_salvaged):,} Platinum trees -> {platinum_path}")

    if args.calibrate:
        gold = read_conllu(Path(args.gold_dev).expanduser())
        report = score_calibration(all_orig, all_salvaged, gold)
        report_path = out_dir / "calibration_report.json"
        _atomic_write(report_path, json.dumps(report, indent=2, ensure_ascii=False))
        print(
            f"\n=== PHASE 4 CALIBRATION ({report['matched_sentences']} sents) ===\n"
            f"  1. Salvage rate       : {report['salvage_rate_pct']:5.2f}% (gate >= {GATE_SALVAGE_RATE_PCT:.1f}%) [{'PASS' if report['gates']['salvage_rate_pass'] else 'FAIL'}]\n"
            f"  2. Content LAS (kept) : {report['post_salvage_content_las_pct']:5.2f}% (raw={report['baseline_content_las_pct']:.2f}%, gate >= {GATE_CONTENT_LAS_PCT:.1f}%) [{'PASS' if report['gates']['content_las_pass'] else 'FAIL'}]\n"
            f"  3. Net patch delta    : {report['net_patch_delta_las']:+5.2f} LAS ({report['patch_set_before_las_pct']:.2f}% -> {report['patch_set_after_las_pct']:.2f}%, gate >= +{GATE_NET_PATCH_DELTA:.1f}) [{'PASS' if report['gates']['net_patch_delta_pass'] else 'FAIL'}]\n"
            f"  4. False-damage rate  : {report['false_damage_rate_pct']:5.2f}% ({report['false_damage_edits']}/{report['applied_edits']} edits, gate <= {GATE_FALSE_DAMAGE_PCT:.1f}%) [{'PASS' if report['gates']['false_damage_pass'] else 'FAIL'}]\n"
            f"  Usage: thoughts/sent={report['usage']['thoughts_per_sent']} | cache_hit={report['usage']['cache_hit_pct']}%\n"
            f"  Verdicts: {report['verdicts']} | Rejects: {report['reject_reasons']}\n"
            f"  Report saved -> {report_path}"
        )


if __name__ == "__main__":
    main()
