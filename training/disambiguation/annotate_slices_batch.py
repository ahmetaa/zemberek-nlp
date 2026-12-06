#!/usr/bin/env python3
"""
Gemini Batch API annotator for Zemberek morphological disambiguation slices.

Pipeline:
  1. Ensures <slice>_candidates.jsonl exists (invoking sibling run.sh candidates if missing).
  2. Formats deduplicated Zemberek analyses with the lean convention prompt and groups
     independent sentences ([S0]..[S{G-1}]) per Batch API request (x-goog-api-key header).
  3. Tracks batches in *_registry.json for crash-safe resume; retries incomplete sentences
     via synchronous generateContent before falling back to candidate 0.
  4. Optionally exports Zemberek's native S:<sentence> .zemberek.txt training format.
"""

import argparse
import copy
import json
import os
import re
import subprocess
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Dict, List, Optional, Set, Tuple

try:
    import requests
except ImportError:
    requests = None

SYSTEM_INSTRUCTION_CORE = """Select the single most accurate Zemberek morphological candidate ID for each ambiguous word (#index) in the Turkish sentence, analyzing syntax, case government, voice, and meaning from context.

Apply Zemberek conventions ONLY to break ties when candidates share the exact same syntactic role and meaning:
- Format: [lemma:POS,SecPOS] stem:POS+sfx:Tag|deriv:Tag→NewPOS. |Zero→Verb = copula (on nominal/adjectival predicates or before -ken/-ysa); |Zero→Noun = nominalized non-noun; :Postp,PCNom/PCDat/PCAbl/PCGen/PCIns = case governed on preceding complement.
- Direct entry vs derivation: When a direct dictionary entry ([belirtmek:Verb], [karşılaşmak:Verb], [gerekli:Adj], [savcı:Noun], [insan:Noun]+lar, [hak:Noun], [var/yok:Adj], [değil:Verb], [ise:Adv]) and a derived/zero-derived form (|Caus, |Become, |Zero→Noun, Num|Zero→Noun|Ness) have identical meaning and role in context, prefer the direct entry with fewer derivations. When candidates differ in actual voice, POS, or meaning (e.g. middle [bulunmak/katılmak:Verb] vs passive [bulmak/katmak:Verb]|Pass), choose strictly by meaning and syntax.
- Lexicalized compounds (cezaevi, milletvekili, kamuoyu, işyeri, başbakan): use unpossessed +A3sg+Case or +leri:A3pl unless possessed by an external modifier.
- 3pl possessor (-ları/-leri): use +A3sg+ları:P3pl rather than +lar:A3pl+ı:P3pl.
- Tag conventions: Relational nouns with a 3rd-person complement (tarafından, nedeniyle, hakkında, içinde, üzerinde, yanında, ardından) -> Noun+A3sg+P3sg+Case (standalone -> :Adv). Percentage "yüzde N" -> [yüz:Num,Card]|Zero→Noun+A3sg+de:Loc. Dotted ordinals ("1.") -> :Num,Ord. Pronouns o/onlar -> :Pron,Pers (human/animate) vs :Pron,Demons (inanimate). Twin Nisba adjectives ([şahsî:Adj] vs [şahsi:Adj]) -> circumflexed lemma. Select ,Prop or ,Abbrv ONLY for capitalized named entities, official titles, or real acronyms (never for lowercase or sentence-initial common words)."""

SINGLE_SYSTEM_INSTRUCTION = (
    SYSTEM_INSTRUCTION_CORE
    + '\n\nReturn ONLY valid JSON: {"<token_index>": <candidate_id>}'
)
GROUPED_SYSTEM_INSTRUCTION = (
    SYSTEM_INSTRUCTION_CORE
    + """

GROUPED INPUT / OUTPUT:
- Disambiguate each independent sentence ([S0], [S1], ...) strictly in isolation using ONLY its own context.
- Return ONLY valid JSON mapping every sentence label ("S0", "S1", ...) to its token-index candidate map:
  {"S0": {"<token_index>": <candidate_id>}, "S1": {"<token_index>": <candidate_id>}}"""
)

API_BASE = "https://generativelanguage.googleapis.com/v1beta"
RETRYABLE_HTTP = frozenset({429, 500, 502, 503, 504})
FAILED_STATES = frozenset({"BATCH_STATE_FAILED", "BATCH_STATE_CANCELLED", "BATCH_STATE_EXPIRED"})
TERMINAL_STATES = FAILED_STATES | {"BATCH_STATE_SUCCEEDED"}
USAGE_KEYS = ("promptTokenCount", "candidatesTokenCount", "thoughtsTokenCount", "cachedContentTokenCount", "totalTokenCount")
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


class GeminiApiError(RuntimeError):
    def __init__(self, message: str, retryable: bool = False) -> None:
        super().__init__(message)
        self.retryable = retryable


@dataclass(frozen=True)
class RunConfig:
    repo_root: Path
    slices_dir: Optional[Path]
    output_dir: Path
    pool: str
    model: str
    api_key: str
    thinking_level: Optional[str]
    thinking_budget: Optional[int]
    batch_size: int = 500
    group_size: int = 5
    max_active_batches: int = 4
    poll_interval: int = 15
    limit: int = 0
    extract_only: bool = False
    dry_run: bool = False
    export_zemberek_txt: bool = False

    def generation_config(self) -> Dict[str, Any]:
        cfg: Dict[str, Any] = {"temperature": 0.0, "responseMimeType": "application/json"}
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


def _ambiguous_tokens(rec: Dict[str, Any]) -> List[Dict[str, Any]]:
    return [t for t in rec.get("tokens", []) if t.get("is_ambiguous", False)]


def _valid_ids(tok: Dict[str, Any]) -> Set[int]:
    return {c["id"] for c in tok.get("candidates", [])}


def _unique_candidates(tok: Dict[str, Any]) -> List[Dict[str, Any]]:
    seen: Set[str] = set()
    out: List[Dict[str, Any]] = []
    for c in tok.get("candidates", []):
        zk = c.get("zemberek_key", "").strip()
        if zk not in seen:
            seen.add(zk)
            out.append(c)
    return out


def _append_tokens(lines: List[str], rec: Dict[str, Any]) -> None:
    for t in _ambiguous_tokens(rec):
        lines.append(f'- #{t["index"]} "{t["surface"]}":')
        for c in _unique_candidates(t):
            lines.append(f'  [{c.get("id", 0)}] {c.get("zemberek_key", "").strip()}')


def format_single_prompt(rec: Dict[str, Any]) -> str:
    lines = [f'Sentence: "{rec["text"]}"', "", "Ambiguous words:"]
    _append_tokens(lines, rec)
    return "\n".join(lines)


def format_grouped_prompt(recs: List[Dict[str, Any]]) -> str:
    blocks = []
    for i, rec in enumerate(recs):
        lines = [f'[S{i}] Sentence: "{rec["text"]}"', "Ambiguous words:"]
        _append_tokens(lines, rec)
        blocks.append("\n".join(lines))
    return "\n\n".join(blocks)


def build_batch_payload(records: List[Dict[str, Any]], display_name: str, cfg: RunConfig) -> Tuple[Dict[str, Any], List[List[str]]]:
    g = max(1, cfg.group_size)
    sys_text = GROUPED_SYSTEM_INSTRUCTION if g > 1 else SINGLE_SYSTEM_INSTRUCTION
    gen_cfg = cfg.generation_config()
    reqs, groups = [], []
    for i in range(0, len(records), g):
        chunk = records[i:i + g]
        groups.append([r["sentence_id"] for r in chunk])
        prompt = format_grouped_prompt(chunk) if g > 1 else format_single_prompt(chunk[0])
        reqs.append({"request": {
            "systemInstruction": {"parts": [{"text": sys_text}]},
            "contents": [{"parts": [{"text": prompt}]}],
            "safetySettings": SAFETY_SETTINGS,
            "generationConfig": gen_cfg,
        }})
    return {"batch": {"displayName": display_name, "inputConfig": {"requests": {"requests": reqs}}}}, groups


def _request_json(method: str, url: str, api_key: str, label: str,
                  payload: Optional[Dict[str, Any]] = None, timeout: int = 120, max_retries: int = 5) -> Dict[str, Any]:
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


def _merge_usage(base: Dict[str, Any], extra: Dict[str, Any]) -> Dict[str, Any]:
    if not extra:
        return dict(base)
    merged = dict(base)
    for k in USAGE_KEYS:
        merged[k] = int(base.get(k, 0)) + int(extra.get(k, 0))
    return merged


def _coerce_token_map(obj: Any) -> Dict[str, int]:
    if not isinstance(obj, dict):
        return {}
    out: Dict[str, int] = {}
    for k, v in obj.items():
        try:
            kn = str(k).lstrip("#").strip()
            if isinstance(v, int) and not isinstance(v, bool):
                out[kn] = v
            elif isinstance(v, str):
                out[kn] = int(v.strip().strip("[]").strip())
        except (ValueError, TypeError):
            continue
    return out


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


def parse_selection_json(text: Optional[str]) -> Dict[str, int]:
    data = _extract_json_dict(text)
    if not data:
        return {}
    if len(data) == 1 and isinstance(data.get("S0"), dict):
        data = data["S0"]
    return _coerce_token_map(data)


def parse_grouped_selection_json(text: Optional[str], expected_count: int) -> Dict[int, Dict[str, int]]:
    data = _extract_json_dict(text)
    if not data:
        return {}
    if expected_count == 1 and not any(isinstance(v, dict) for v in data.values()):
        single = _coerce_token_map(data)
        return {0: single} if single else {}
    out: Dict[int, Dict[str, int]] = {}
    for k, v in data.items():
        kc = str(k).strip().strip("[]").strip()
        if kc.upper().startswith("S"):
            kc = kc[1:]
        try:
            idx = int(kc)
        except ValueError:
            continue
        if 0 <= idx < expected_count:
            tmap = _coerce_token_map(v)
            if tmap:
                out[idx] = tmap
    return out


def _extract_text(resp_obj: Dict[str, Any]) -> str:
    cands = resp_obj.get("candidates", [])
    if not cands:
        return ""
    for part in reversed(cands[0].get("content", {}).get("parts", [])):
        if "text" in part and not part.get("thought", False):
            return part["text"]
    return ""


def _retry_sentence(rec: Dict[str, Any], existing: Dict[str, int], cfg: RunConfig, max_retries: int = 3) -> Tuple[Dict[str, int], Dict[str, Any]]:
    url = f"{API_BASE}/models/{cfg.model}:generateContent"
    payload = {
        "systemInstruction": {"parts": [{"text": SINGLE_SYSTEM_INSTRUCTION}]},
        "contents": [{"parts": [{"text": format_single_prompt(rec)}]}],
        "safetySettings": SAFETY_SETTINGS,
        "generationConfig": cfg.generation_config(),
    }
    amb = _ambiguous_tokens(rec)
    combined = {str(t["index"]): existing[str(t["index"])] for t in amb if existing.get(str(t["index"])) in _valid_ids(t)}
    usage: Dict[str, Any] = {}
    for attempt in range(max_retries):
        try:
            data = _request_json("POST", url, cfg.api_key, f"retry {rec['sentence_id']}", payload, timeout=60, max_retries=2)
            usage = _merge_usage(usage, data.get("usageMetadata", {}))
            parsed = parse_selection_json(_extract_text(data))
            for t in amb:
                k = str(t["index"])
                if k not in combined and parsed.get(k) in _valid_ids(t):
                    combined[k] = parsed[k]
            if len(combined) == len(amb):
                return combined, usage
        except GeminiApiError as e:
            if not e.retryable:
                raise
        time.sleep(1.5 * (attempt + 1))
    return combined, usage


def _atomic_write(path: Path, text: str) -> None:
    tmp = path.with_name(path.name + ".tmp")
    tmp.write_text(text, encoding="utf-8")
    os.replace(tmp, path)


def _write_jsonl(path: Path, records: List[Dict[str, Any]], completed: Dict[str, Dict[str, Any]]) -> None:
    tmp = path.with_name(path.name + ".tmp")
    with open(tmp, "w", encoding="utf-8") as f:
        for r in records:
            if r["sentence_id"] in completed:
                f.write(json.dumps(completed[r["sentence_id"]], ensure_ascii=False) + "\n")
    os.replace(tmp, path)


def export_to_zemberek_native_txt(annotated_jsonl: Path, output_txt: Path) -> None:
    """Exports Zemberek S:<sentence> format, placing '*' on the selected parse when len(cands) > 1."""
    tmp = output_txt.with_name(output_txt.name + ".tmp")
    with open(annotated_jsonl, "r", encoding="utf-8") as fin, open(tmp, "w", encoding="utf-8") as fout:
        for line in fin:
            if not line.strip():
                continue
            rec = json.loads(line)
            fout.write(f"S:{rec['text']}\n")
            for t in rec.get("tokens", []):
                fout.write(f"{t['surface']}\n")
                sel_id = t.get("selected_candidate_id", 0)
                cands = t.get("candidates", [])
                for c in cands:
                    star = "*" if (len(cands) > 1 and c.get("id") == sel_id) else ""
                    fout.write(f"{c['zemberek_key']}{star}\n")
    os.replace(tmp, output_txt)


def _ensure_candidates(candidates_path: Path, cfg: RunConfig) -> None:
    if candidates_path.exists() and candidates_path.stat().st_size > 0:
        print(f"  [STAGE 1] Found candidates JSONL: {candidates_path}")
        return
    if cfg.slices_dir is None:
        raise FileNotFoundError(f"Missing {candidates_path}; pass --slices-dir to extract automatically.")
    runner = Path(__file__).resolve().parent / "run.sh"
    subprocess.run(
        [str(runner), "candidates", "--slicesDir", str(cfg.slices_dir),
         "--outputDir", str(cfg.output_dir), "--pool", cfg.pool, "--threads", "16"],
        cwd=str(cfg.repo_root), check=True,
    )


def _apply_batch(b_entry: Dict[str, Any], status: Dict[str, Any], lookup: Dict[str, Dict[str, Any]],
                 completed: Dict[str, Dict[str, Any]], completed_ids: Set[str],
                 registry: Dict[str, Any], cfg: RunConfig) -> int:
    inlined = status.get("response", {}).get("inlinedResponses", {}).get("inlinedResponses", [])
    groups = b_entry.get("request_groups") or [[sid] for sid in b_entry["sentence_ids"]]
    retries = 0
    for r_idx, sids in enumerate(groups):
        resp_obj = inlined[r_idx].get("response", {}) if r_idx < len(inlined) else {}
        text = _extract_text(resp_obj)
        req_usage = resp_obj.get("usageMetadata", {})
        parsed_group = parse_grouped_selection_json(text, len(sids)) if len(sids) > 1 else {0: parse_selection_json(text)}

        for g_idx, sid in enumerate(sids):
            orig = lookup.get(sid)
            if not orig:
                continue
            ann = copy.deepcopy(orig)
            batch_sel = parsed_group.get(g_idx, {})
            usage = dict(req_usage) if g_idx == 0 else {}
            amb = _ambiguous_tokens(ann)
            batch_valid = {str(t["index"]) for t in amb if batch_sel.get(str(t["index"])) in _valid_ids(t)}

            final_sel = dict(batch_sel)
            if len(batch_valid) < len(amb):
                retries += 1
                final_sel, retry_usage = _retry_sentence(ann, batch_sel, cfg)
                usage = _merge_usage(usage, retry_usage)
            if usage:
                ann["llm_usage"] = usage

            complete = True
            for t in amb:
                k = str(t["index"])
                cids = [c["id"] for c in t.get("candidates", [])]
                chosen = final_sel.get(k)
                if chosen is not None and chosen in cids:
                    t["selected_candidate_id"] = chosen
                    kind = "llm_batch" if (k in batch_valid and batch_sel.get(k) == chosen) else "llm_retry"
                    t["selection_method"] = f"{kind}_{cfg.model}"
                else:
                    t["selected_candidate_id"] = cids[0] if cids else 0
                    t["selection_method"] = "fallback_top"
                    complete = False
                    print(f"    [WARN] Fallback on {sid} token #{k} ({t.get('surface')})")
            ann["is_complete"] = complete
            completed[sid] = ann
            if complete and sid not in completed_ids:
                completed_ids.add(sid)
                registry["completed_sentence_ids"].append(sid)
    return retries


def process_single_slice(slice_name: str, cfg: RunConfig) -> None:
    root = cfg.output_dir / cfg.pool
    candidates_path = root / "candidates" / f"{slice_name}_candidates.jsonl"
    registry_path = root / "registries" / f"{slice_name}_registry.json"
    annotated_path = root / "annotated" / f"{slice_name}_annotated.jsonl"
    summary_path = root / "reports" / f"{slice_name}_summary.json"
    for p in (candidates_path, registry_path, annotated_path, summary_path):
        p.parent.mkdir(parents=True, exist_ok=True)

    print(f"\n=== SLICE: {slice_name} ===")
    _ensure_candidates(candidates_path, cfg)

    with open(candidates_path, "r", encoding="utf-8") as f:
        records = [json.loads(line) for line in f if line.strip()]
    if cfg.limit > 0:
        records = records[:cfg.limit]

    total_toks = sum(len(r.get("tokens", [])) for r in records)
    total_amb = sum(len(_ambiguous_tokens(r)) for r in records)
    print(f"  [LOADED] {len(records):,} sents | {total_toks:,} tokens | {total_amb:,} ambiguous")

    if cfg.extract_only:
        return
    if cfg.dry_run:
        g = max(1, cfg.group_size)
        sys_txt = GROUPED_SYSTEM_INSTRUCTION if g > 1 else SINGLE_SYSTEM_INSTRUCTION
        n_req = (len(records) + g - 1) // g
        user_chars = sum(len(format_grouped_prompt(records[i:i + g]) if g > 1 else format_single_prompt(records[i]))
                         for i in range(0, len(records), g))
        if records:
            sample = format_grouped_prompt(records[:g]) if g > 1 else format_single_prompt(records[0])
            print(f"\n  [DRY-RUN] Sample prompt (model={cfg.model}):\n  " + "-" * 60)
            print("\n".join(f"  {ln}" for ln in sample.splitlines()))
            print("  " + "-" * 60)
        print(f"  [DRY-RUN] model={cfg.model} level={cfg.thinking_level or '-'} "
              f"budget={cfg.thinking_budget if cfg.thinking_level is None else '-'} | "
              f"{g} sents/req -> {n_req:,} reqs | sys={len(sys_txt):,} chars | "
              f"total_input={user_chars + len(sys_txt) * n_req:,} chars")
        return

    if requests is None:
        raise RuntimeError("Install 'requests' to call the Gemini API (pip install -r requirements.txt).")
    if not cfg.api_key:
        raise ValueError("GEMINI_API_KEY or GOOGLE_API_KEY environment variable is required.")

    registry = {"batches": [], "completed_sentence_ids": []}
    if registry_path.is_file():
        try:
            registry = json.loads(registry_path.read_text(encoding="utf-8"))
        except ValueError:
            pass

    completed: Dict[str, Dict[str, Any]] = {}
    if annotated_path.is_file():
        with open(annotated_path, "r", encoding="utf-8") as f:
            for line in f:
                if line.strip():
                    obj = json.loads(line)
                    completed[obj["sentence_id"]] = obj

    completed_ids = {
        sid for sid, obj in completed.items()
        if all(str(t.get("selection_method", "")).startswith("llm_") for t in _ambiguous_tokens(obj))
    }

    short_circuited = False
    for r in records:
        sid = r["sentence_id"]
        if sid not in completed_ids and not _ambiguous_tokens(r):
            ann = copy.deepcopy(r)
            ann["is_complete"] = True
            completed[sid] = ann
            completed_ids.add(sid)
            short_circuited = True
    registry["completed_sentence_ids"] = sorted(completed_ids)
    if short_circuited:
        _write_jsonl(annotated_path, records, completed)
        _atomic_write(registry_path, json.dumps(registry, indent=2, ensure_ascii=False))

    enqueued = set(completed_ids)
    for b in registry.get("batches", []):
        if b.get("state") not in TERMINAL_STATES:
            enqueued.update(b.get("sentence_ids", []))

    pending = [(i, r) for i, r in enumerate(records) if r["sentence_id"] not in enqueued]
    chunks = [(pending[i][0], [r for _, r in pending[i:i + cfg.batch_size]])
              for i in range(0, len(pending), cfg.batch_size)]
    lookup = {r["sentence_id"]: r for r in records}
    retry_counts: Dict[str, int] = {}
    ptr = submit_fails = single_retries = 0
    t0 = time.time()
    submit_url = f"{API_BASE}/models/{cfg.model}:batchGenerateContent"

    while True:
        active = [b for b in registry["batches"] if b.get("state") not in TERMINAL_STATES]
        while len(active) < cfg.max_active_batches and ptr < len(chunks):
            s_idx, chunk_recs = chunks[ptr]
            name = f"{slice_name}_{s_idx}_{s_idx + len(chunk_recs) - 1}_{int(time.time())}"
            payload, groups = build_batch_payload(chunk_recs, name, cfg)
            print(f"  [SUBMIT] {name} ({len(chunk_recs)} sents, {len(groups)} reqs, model={cfg.model})")
            try:
                resp = _request_json("POST", submit_url, cfg.api_key, f"submit {name}", payload)
            except GeminiApiError as e:
                if not e.retryable:
                    raise
                submit_fails += 1
                print(f"    [WARN] Transient submit failure ({submit_fails}/{MAX_SUBMIT_FAILURES}): {e}")
                if submit_fails >= MAX_SUBMIT_FAILURES:
                    raise
                break
            submit_fails = 0
            ptr += 1
            entry = {
                "name": resp.get("name"), "displayName": name, "start_idx": s_idx,
                "count": len(chunk_recs), "group_size": cfg.group_size,
                "sentence_ids": [r["sentence_id"] for r in chunk_recs],
                "request_groups": groups, "state": "BATCH_STATE_PENDING", "create_time": time.time(),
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
            state = status.get("metadata", {}).get("state", "UNKNOWN")
            entry["state"] = state
            print(f"  [{time.strftime('%H:%M:%S')}] {entry['displayName']}: {state} {status.get('metadata', {}).get('batchStats', {})}")
            if state == "BATCH_STATE_SUCCEEDED":
                single_retries += _apply_batch(entry, status, lookup, completed, completed_ids, registry, cfg)
                _write_jsonl(annotated_path, records, completed)
                _atomic_write(registry_path, json.dumps(registry, indent=2, ensure_ascii=False))
            elif state in FAILED_STATES:
                requeue = [lookup[sid] for sid in entry.get("sentence_ids", [])
                           if sid not in completed_ids and sid in lookup
                           and retry_counts.setdefault(sid, 0) < MAX_BATCH_RETRIES]
                for r in requeue:
                    retry_counts[r["sentence_id"]] += 1
                if requeue:
                    print(f"    [RE-QUEUE] {len(requeue)} sents from {bname}")
                    chunks.append((entry.get("start_idx", 0), requeue))
                _atomic_write(registry_path, json.dumps(registry, indent=2, ensure_ascii=False))

        if ptr >= len(chunks) and not any(b.get("state") not in TERMINAL_STATES for b in registry["batches"]):
            break
        time.sleep(cfg.poll_interval)

    if cfg.export_zemberek_txt:
        if not annotated_path.is_file():
            _write_jsonl(annotated_path, records, completed)
        export_to_zemberek_native_txt(annotated_path, annotated_path.parent / f"{slice_name}.zemberek.txt")

    llm_ok = sum(
        1 for r in records if r["sentence_id"] in completed
        for t in _ambiguous_tokens(completed[r["sentence_id"]])
        if str(t.get("selection_method", "")).startswith("llm_")
    )
    usage_sum = lambda k: sum(r.get("llm_usage", {}).get(k, 0) for r in completed.values())
    p_tok, c_tok, th_tok = usage_sum("promptTokenCount"), usage_sum("candidatesTokenCount"), usage_sum("thoughtsTokenCount")
    pct = 100.0 if total_amb == 0 else round(llm_ok / total_amb * 100.0, 3)
    summary = {
        "slice_name": slice_name, "model": cfg.model, "group_size": cfg.group_size,
        "thinking_level": cfg.thinking_level, "thinking_budget": cfg.thinking_budget,
        "total_sentences": len(completed), "total_tokens": total_toks,
        "total_ambiguous_tokens": total_amb, "llm_disambiguated_tokens": llm_ok,
        "fallback_tokens": total_amb - llm_ok, "single_sentence_retries": single_retries,
        "llm_success_rate_pct": pct,
        "usage": {"prompt_tokens": p_tok, "cached_tokens": usage_sum("cachedContentTokenCount"),
                  "candidates_tokens": c_tok, "thoughts_tokens": th_tok, "total_tokens": p_tok + c_tok + th_tok},
        "elapsed_seconds": round(time.time() - t0, 1),
        "paths": {"candidates_jsonl": str(candidates_path), "annotated_jsonl": str(annotated_path)},
    }
    _atomic_write(summary_path, json.dumps(summary, indent=2, ensure_ascii=False))
    print(f"  [COMPLETE] {slice_name}: {llm_ok:,}/{total_amb:,} ({pct}%) -> {annotated_path}")


def parse_slice_numbers(spec: str) -> List[int]:
    nums: List[int] = []
    for part in (p.strip() for p in spec.split(",") if p.strip()):
        if "-" in part:
            a, b = part.split("-", 1)
            nums.extend(range(int(a), int(b) + 1))
        else:
            nums.append(int(part))
    return sorted(set(nums))


def _find_repo_root() -> Path:
    d = Path(__file__).resolve().parent
    try:
        out = subprocess.check_output(["git", "-C", str(d), "rev-parse", "--show-toplevel"],
                                      stderr=subprocess.DEVNULL, text=True).strip()
        if out:
            return Path(out)
    except (OSError, subprocess.SubprocessError):
        pass
    return d.parent.parent


def main() -> None:
    repo_root = _find_repo_root()
    for env_path in (Path(".env"), Path(".env.local"), repo_root / ".env"):
        load_env(env_path)

    p = argparse.ArgumentParser(description="Annotate Zemberek disambiguation slices via the Gemini Batch API.")
    p.add_argument("--model", required=True, help="Gemini model ID (required, no default).")
    p.add_argument("--slices-dir", default=None, help="Root dir containing test_slices/ and train_slices/ (required unless --input-file).")
    p.add_argument("--output-dir", required=True, help="Output root dir (required).")
    p.add_argument("--pool", choices=["test", "train"], default="test", help="Slice pool (default: test).")
    p.add_argument("--slices", default="1", help="Slice index or range, e.g. '1', '1-5', '1,3,5' (default: '1').")
    p.add_argument("--input-file", default=None, help="Single slice .txt path (overrides --slices).")
    p.add_argument("--thinking-level", type=str.upper, choices=["LOW", "MEDIUM", "HIGH", "XHIGH"], default=None,
                   help="Gemini thinkingLevel (default: MEDIUM unless --thinking-budget is given).")
    p.add_argument("--thinking-budget", type=int, default=None, help="Numeric Gemini thinkingBudget (alternative to --thinking-level).")
    p.add_argument("--batch-size", type=int, default=500, help="Sentences per Batch API job (default: 500).")
    p.add_argument("--group-size", type=int, default=5, help="Sentences per Batch API request (default: 5).")
    p.add_argument("--max-active-batches", type=int, default=4, help="Max concurrent Batch API jobs (default: 4).")
    p.add_argument("--poll-interval", type=int, default=15, help="Seconds between status polls (default: 15).")
    p.add_argument("--limit", type=int, default=0, help="Max sentences per slice (0 = all).")
    p.add_argument("--extract-only", action="store_true", help="Only extract *_candidates.jsonl without calling the LLM.")
    p.add_argument("--dry-run", action="store_true", help="Print sample prompt and payload size estimates only.")
    p.add_argument("--export-zemberek-txt", action="store_true", help="Also write native S:<sentence> .zemberek.txt.")
    args = p.parse_args()

    if not args.input_file and not args.slices_dir:
        p.error("--slices-dir is required unless --input-file is provided.")
    if args.group_size < 1 or args.batch_size < 1 or args.max_active_batches < 1:
        p.error("--group-size, --batch-size, and --max-active-batches must be >= 1.")
    if args.thinking_level is not None and args.thinking_budget is not None:
        p.error("Specify at most one of --thinking-level or --thinking-budget.")

    thinking_level = args.thinking_level or ("MEDIUM" if args.thinking_budget is None else None)
    api_key = (os.environ.get("GEMINI_API_KEY") or os.environ.get("GOOGLE_API_KEY") or "").strip().strip("'\"")
    cfg = RunConfig(
        repo_root=repo_root,
        slices_dir=Path(args.slices_dir).expanduser() if args.slices_dir else None,
        output_dir=Path(args.output_dir).expanduser(),
        pool=args.pool,
        model=args.model,
        api_key=api_key,
        thinking_level=thinking_level,
        thinking_budget=args.thinking_budget,
        batch_size=args.batch_size,
        group_size=args.group_size,
        max_active_batches=args.max_active_batches,
        poll_interval=args.poll_interval,
        limit=args.limit,
        extract_only=args.extract_only,
        dry_run=args.dry_run,
        export_zemberek_txt=args.export_zemberek_txt,
    )
    targets = ([Path(args.input_file).expanduser().resolve().stem] if args.input_file
               else [f"{args.pool}_slice_{n:03d}" for n in parse_slice_numbers(args.slices)])
    for sname in targets:
        process_single_slice(sname, cfg)


if __name__ == "__main__":
    main()
