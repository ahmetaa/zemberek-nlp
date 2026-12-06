#!/usr/bin/env python3
"""
Zemberek morphological disambiguation slice annotator using the Gemini Batch API.

Workflow for each slice (test_slice_XXX.txt or train_slice_XXX.txt):
  1. Candidate extraction:
     Uses ZCS-v2 <slice_name>_candidates.jsonl produced by SliceCandidateGenerator
     (invoking sibling run.sh candidates automatically if missing).
  2. Lean prompt formatting:
     Formats sentences using only Zemberek's native analysis strings
     (zemberek_key / SingleAnalysis.formatLong()) for ambiguous tokens (#index "surface"),
     deduplicating byte-identical homograph candidates and optionally grouping multiple
     independent sentences per request (--group-size, default: 5).
  3. Asynchronous Gemini Batch API (batchGenerateContent):
     Submits requests with the x-goog-api-key header, crash-safe registry checkpointing,
     and automatic resume.
  4. Completeness validation & single-sentence retry:
     Verifies every ambiguous token received a valid candidate ID; retries incomplete
     sentences via synchronous generateContent before falling back to candidate 0.
     Optionally exports Zemberek's native S:<sentence> .zemberek.txt training format.
"""

import argparse
import copy
import json
import os
import re
import subprocess
import time
from pathlib import Path
from typing import Any, Dict, List, Optional, Set, Tuple

try:
    import requests
except ImportError:
    requests = None


# ==============================================================================
# 1. LEAN ZEMBEREK CONVENTION SYSTEM INSTRUCTION
# ==============================================================================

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
RETRYABLE_HTTP_CODES = frozenset({429, 500, 502, 503, 504})
FAILED_BATCH_STATES = frozenset({
    "BATCH_STATE_FAILED",
    "BATCH_STATE_CANCELLED",
    "BATCH_STATE_EXPIRED",
})
TERMINAL_BATCH_STATES = FAILED_BATCH_STATES | {"BATCH_STATE_SUCCEEDED"}
USAGE_KEYS = (
    "promptTokenCount",
    "candidatesTokenCount",
    "thoughtsTokenCount",
    "cachedContentTokenCount",
    "totalTokenCount",
)
SAFETY_SETTINGS = [
    {"category": "HARM_CATEGORY_HARASSMENT", "threshold": "BLOCK_NONE"},
    {"category": "HARM_CATEGORY_HATE_SPEECH", "threshold": "BLOCK_NONE"},
    {"category": "HARM_CATEGORY_SEXUALLY_EXPLICIT", "threshold": "BLOCK_NONE"},
    {"category": "HARM_CATEGORY_DANGEROUS_CONTENT", "threshold": "BLOCK_NONE"},
]
MAX_CONSECUTIVE_SUBMIT_FAILURES = 5
MAX_FAILED_BATCH_RETRIES = 2


class GeminiApiError(RuntimeError):
    """Gemini REST error distinguishing permanent (e.g. 400/403/404) from transient failures."""

    def __init__(self, message: str, retryable: bool = False) -> None:
        super().__init__(message)
        self.retryable = retryable


# ==============================================================================
# 2. RECORD & PROMPT HELPERS
# ==============================================================================

def load_env(filepath: Path) -> None:
    """Loads KEY=VALUE pairs from a .env file without overriding existing env vars."""
    if not filepath.is_file():
        return
    with open(filepath, "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if line and not line.startswith("#") and "=" in line:
                k, v = line.split("=", 1)
                os.environ.setdefault(k.strip(), v.strip().strip("'").strip('"'))


def _ambiguous_tokens(rec: Dict[str, Any]) -> List[Dict[str, Any]]:
    return [t for t in rec.get("tokens", []) if t.get("is_ambiguous", False)]


def _valid_candidate_ids(token: Dict[str, Any]) -> Set[int]:
    return {c["id"] for c in token.get("candidates", [])}


def get_unique_candidates(token: Dict[str, Any]) -> List[Dict[str, Any]]:
    """
    Deduplicates candidates with identical zemberek_key strings (caused by lexicon
    homograph twins), keeping the first (lowest-ID) candidate for each unique parse.
    """
    seen: Set[str] = set()
    unique: List[Dict[str, Any]] = []
    for c in token.get("candidates", []):
        zk = c.get("zemberek_key", "").strip()
        if zk not in seen:
            seen.add(zk)
            unique.append(c)
    return unique


def _append_ambiguous_tokens(lines: List[str], rec: Dict[str, Any]) -> None:
    for t in _ambiguous_tokens(rec):
        lines.append(f'- #{t["index"]} "{t["surface"]}":')
        for c in get_unique_candidates(t):
            lines.append(f'  [{c.get("id", 0)}] {c.get("zemberek_key", "").strip()}')


def format_single_prompt(rec: Dict[str, Any]) -> str:
    """Formats a single sentence using only deduplicated Zemberek native analyses."""
    lines = [f'Sentence: "{rec["text"]}"', "", "Ambiguous words:"]
    _append_ambiguous_tokens(lines, rec)
    return "\n".join(lines)


def format_grouped_prompt(group_recs: List[Dict[str, Any]]) -> str:
    """Formats independent sentences ([S0], [S1], ...) into one Batch API prompt."""
    blocks: List[str] = []
    for g_idx, rec in enumerate(group_recs):
        lines = [f'[S{g_idx}] Sentence: "{rec["text"]}"', "Ambiguous words:"]
        _append_ambiguous_tokens(lines, rec)
        blocks.append("\n".join(lines))
    return "\n\n".join(blocks)


def ensure_candidates_jsonl(
    repo_root: Path,
    slices_dir: Optional[Path],
    output_dir: Path,
    pool: str,
    candidates_path: Path,
) -> None:
    """Invokes sibling run.sh candidates if <slice_name>_candidates.jsonl is missing."""
    if candidates_path.exists() and candidates_path.stat().st_size > 0:
        print(f"  [STAGE 1] Found ZCS-v2 candidates JSONL: {candidates_path}")
        return
    if slices_dir is None:
        raise FileNotFoundError(
            f"Candidate file not found: {candidates_path}. "
            "Pass --slices-dir to auto-extract candidates."
        )
    runner = Path(__file__).resolve().parent / "run.sh"
    cmd = [
        str(runner), "candidates",
        "--slicesDir", str(slices_dir),
        "--outputDir", str(output_dir),
        "--pool", pool,
        "--threads", "16",
    ]
    print(f"  [STAGE 1] Extracting candidates via {runner.name} candidates...")
    subprocess.run(cmd, cwd=str(repo_root), check=True)


# ==============================================================================
# 3. GEMINI REST API & JSON RESPONSE PARSING
# ==============================================================================

def build_generation_config(
    thinking_level: Optional[str] = None,
    thinking_budget: Optional[int] = None,
) -> Dict[str, Any]:
    cfg: Dict[str, Any] = {
        "temperature": 0.0,
        "responseMimeType": "application/json",
    }
    if thinking_level:
        cfg["thinkingConfig"] = {"thinkingLevel": thinking_level.upper()}
    elif thinking_budget is not None and thinking_budget >= 0:
        cfg["thinkingConfig"] = {"thinkingBudget": thinking_budget}
    return cfg


def build_batch_payload(
    records: List[Dict[str, Any]],
    display_name: str,
    thinking_level: Optional[str] = None,
    thinking_budget: Optional[int] = None,
    group_size: int = 5,
) -> Tuple[Dict[str, Any], List[List[str]]]:
    gen_cfg = build_generation_config(thinking_level, thinking_budget)
    eff_group = max(1, group_size)
    sys_text = GROUPED_SYSTEM_INSTRUCTION if eff_group > 1 else SINGLE_SYSTEM_INSTRUCTION
    requests_list: List[Dict[str, Any]] = []
    request_groups: List[List[str]] = []

    for start in range(0, len(records), eff_group):
        grp = records[start:start + eff_group]
        request_groups.append([r["sentence_id"] for r in grp])
        prompt = format_grouped_prompt(grp) if eff_group > 1 else format_single_prompt(grp[0])
        requests_list.append({
            "request": {
                "systemInstruction": {"parts": [{"text": sys_text}]},
                "contents": [{"parts": [{"text": prompt}]}],
                "safetySettings": SAFETY_SETTINGS,
                "generationConfig": gen_cfg,
            }
        })

    return {
        "batch": {
            "displayName": display_name,
            "inputConfig": {"requests": {"requests": requests_list}},
        }
    }, request_groups


def _request_json(
    method: str,
    url: str,
    api_key: str,
    label: str,
    payload: Optional[Dict[str, Any]] = None,
    timeout: int = 120,
    max_retries: int = 5,
) -> Dict[str, Any]:
    headers = {"x-goog-api-key": api_key}
    for attempt in range(max_retries):
        try:
            resp = requests.request(method, url, headers=headers, json=payload, timeout=timeout)
            if resp.status_code == 200:
                return resp.json()
            if resp.status_code in RETRYABLE_HTTP_CODES:
                wait_s = (2 ** attempt) * 2.0 + 1.0
                print(f"    [HTTP {resp.status_code}] Transient error ({label}); retrying in {wait_s:.1f}s...")
                time.sleep(wait_s)
                continue
            raise GeminiApiError(
                f"{label} failed (HTTP {resp.status_code}): {resp.text}",
                retryable=False,
            )
        except (requests.exceptions.RequestException, ValueError) as e:
            if attempt == max_retries - 1:
                raise GeminiApiError(f"{label} failed after {max_retries} attempts: {e}", retryable=True) from e
            wait_s = (2 ** attempt) * 2.0 + 1.0
            print(f"    [NET WARN] {label} ({e}); retrying in {wait_s:.1f}s...")
            time.sleep(wait_s)
    raise GeminiApiError(f"Exceeded max retries for {label}.", retryable=True)


def merge_usage_metadata(base: Dict[str, Any], extra: Dict[str, Any]) -> Dict[str, Any]:
    if not base:
        return dict(extra) if extra else {}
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
            k_norm = str(k).lstrip("#").strip()
            if isinstance(v, int) and not isinstance(v, bool):
                out[k_norm] = v
            elif isinstance(v, str):
                out[k_norm] = int(v.strip().lstrip("[").rstrip("]").strip())
        except (ValueError, TypeError):
            continue
    return out


def _extract_json_dict(text: Optional[str]) -> Optional[Dict[str, Any]]:
    if not text:
        return None
    cleaned = text.strip()
    if cleaned.startswith("```"):
        cleaned = re.sub(r"^```(?:json)?\s*", "", cleaned)
        cleaned = re.sub(r"\s*```$", "", cleaned).strip()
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
        k_clean = str(k).strip().lstrip("[").rstrip("]").strip()
        if k_clean.upper().startswith("S"):
            k_clean = k_clean[1:]
        try:
            g_idx = int(k_clean)
        except ValueError:
            continue
        if 0 <= g_idx < expected_count:
            tmap = _coerce_token_map(v)
            if tmap:
                out[g_idx] = tmap
    return out


def extract_text_from_candidate(resp_obj: Dict[str, Any]) -> str:
    """Returns the last non-thought text part from a Gemini candidate response."""
    cands = resp_obj.get("candidates", [])
    if not cands:
        return ""
    for part in reversed(cands[0].get("content", {}).get("parts", [])):
        if "text" in part and not part.get("thought", False):
            return part["text"]
    return ""


def call_single_sentence_retry(
    api_key: str,
    rec: Dict[str, Any],
    existing_sel: Dict[str, int],
    model: str,
    thinking_level: Optional[str] = None,
    thinking_budget: Optional[int] = None,
    max_retries: int = 3,
) -> Tuple[Dict[str, int], Dict[str, Any]]:
    """
    Retries a single sentence via synchronous generateContent to fill any ambiguous
    token indices that were missing or invalid in the Batch API response.
    """
    url = f"{API_BASE}/models/{model}:generateContent"
    payload = {
        "systemInstruction": {"parts": [{"text": SINGLE_SYSTEM_INSTRUCTION}]},
        "contents": [{"parts": [{"text": format_single_prompt(rec)}]}],
        "safetySettings": SAFETY_SETTINGS,
        "generationConfig": build_generation_config(thinking_level, thinking_budget),
    }
    amb_tokens = _ambiguous_tokens(rec)
    combined_sel: Dict[str, int] = {}
    for t in amb_tokens:
        k = str(t["index"])
        if existing_sel.get(k) in _valid_candidate_ids(t):
            combined_sel[k] = existing_sel[k]

    accum_usage: Dict[str, Any] = {}
    for attempt in range(max_retries):
        try:
            data = _request_json(
                "POST", url, api_key, f"retry {rec['sentence_id']}",
                payload=payload, timeout=60, max_retries=2,
            )
            accum_usage = merge_usage_metadata(accum_usage, data.get("usageMetadata", {}))
            parsed = parse_selection_json(extract_text_from_candidate(data))
            for t in amb_tokens:
                k = str(t["index"])
                if k not in combined_sel and parsed.get(k) in _valid_candidate_ids(t):
                    combined_sel[k] = parsed[k]
            if len(combined_sel) == len(amb_tokens):
                return combined_sel, accum_usage
        except GeminiApiError as e:
            if not e.retryable:
                raise
        time.sleep(1.5 * (attempt + 1))
    return combined_sel, accum_usage


# ==============================================================================
# 4. CHECKPOINTING, EXPORT & SLICE ORCHESTRATOR
# ==============================================================================

def _atomic_write_text(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    tmp.write_text(text, encoding="utf-8")
    os.replace(tmp, path)


def _write_annotated_jsonl(
    annotated_path: Path,
    records: List[Dict[str, Any]],
    completed: Dict[str, Dict[str, Any]],
) -> None:
    annotated_path.parent.mkdir(parents=True, exist_ok=True)
    tmp = annotated_path.with_name(annotated_path.name + ".tmp")
    with open(tmp, "w", encoding="utf-8") as out_f:
        for r in records:
            sid = r["sentence_id"]
            if sid in completed:
                out_f.write(json.dumps(completed[sid], ensure_ascii=False) + "\n")
    os.replace(tmp, annotated_path)


def load_registry(path: Path) -> Dict[str, Any]:
    if path.is_file():
        try:
            return json.loads(path.read_text(encoding="utf-8"))
        except ValueError:
            pass
    return {"batches": [], "completed_sentence_ids": []}


def save_registry(path: Path, data: Dict[str, Any]) -> None:
    _atomic_write_text(path, json.dumps(data, indent=2, ensure_ascii=False))


def export_to_zemberek_native_txt(annotated_jsonl_path: Path, output_txt_path: Path) -> None:
    """Exports Zemberek native S:<sentence> text format with '*' on selected parses."""
    tmp = output_txt_path.with_name(output_txt_path.name + ".tmp")
    with open(annotated_jsonl_path, "r", encoding="utf-8") as in_f, \
         open(tmp, "w", encoding="utf-8") as out_f:
        for line in in_f:
            line = line.strip()
            if not line:
                continue
            rec = json.loads(line)
            out_f.write(f"S:{rec['text']}\n")
            for t in rec.get("tokens", []):
                out_f.write(f"{t['surface']}\n")
                sel_id = t.get("selected_candidate_id", 0)
                cands = t.get("candidates", [])
                for c in cands:
                    star = "*" if (len(cands) > 1 and c.get("id") == sel_id) else ""
                    out_f.write(f"{c['zemberek_key']}{star}\n")
    os.replace(tmp, output_txt_path)


def _print_dry_run(
    slice_name: str,
    records: List[Dict[str, Any]],
    model: str,
    thinking_level: Optional[str],
    thinking_budget: Optional[int],
    group_size: int,
) -> None:
    total = len(records)
    eff_group = max(1, group_size)
    sys_text = GROUPED_SYSTEM_INSTRUCTION if eff_group > 1 else SINGLE_SYSTEM_INSTRUCTION
    num_requests = (total + eff_group - 1) // eff_group
    sample_prompt = ""
    if records:
        sample_prompt = (
            format_grouped_prompt(records[:eff_group])
            if eff_group > 1
            else format_single_prompt(records[0])
        )
    total_user_chars = sum(
        len(
            format_grouped_prompt(records[i:i + eff_group])
            if eff_group > 1
            else format_single_prompt(records[i])
        )
        for i in range(0, total, eff_group)
    )
    sys_chars = len(sys_text)
    total_input_chars = total_user_chars + sys_chars * num_requests

    print(f"\n  [DRY-RUN] Sample Prompt (first {min(eff_group, total)} sentence(s), model={model}):")
    print("  " + "-" * 72)
    for pline in sample_prompt.splitlines():
        print(f"  {pline}")
    print("  " + "-" * 72)
    print(f"  [DRY-RUN SIZE ESTIMATES for {total:,} sentences ({slice_name})]:")
    print(f"    Model:                  {model}")
    print(f"    Thinking config:        level={thinking_level or '-'}, budget={thinking_budget if thinking_level is None else '-'}")
    print(f"    Group size / requests:  {eff_group} sents/request -> {num_requests:,} requests")
    print(f"    System instruction:     {sys_chars:,} chars (~{sys_chars // 4:,} rough tok/request)")
    print(f"    Avg user prompt:        {total_user_chars / max(1, total):,.0f} chars/sent")
    print(f"    Total input payload:    {total_input_chars:,} chars")


def _apply_batch_results(
    b_entry: Dict[str, Any],
    status_data: Dict[str, Any],
    record_lookup: Dict[str, Dict[str, Any]],
    completed_out: Dict[str, Dict[str, Any]],
    completed_ids: Set[str],
    registry: Dict[str, Any],
    api_key: str,
    model: str,
    thinking_level: Optional[str],
    thinking_budget: Optional[int],
) -> int:
    """Applies one succeeded batch job's inline responses and retries incomplete sentences."""
    inlined = (
        status_data.get("response", {})
        .get("inlinedResponses", {})
        .get("inlinedResponses", [])
    )
    request_groups = b_entry.get("request_groups") or [[sid] for sid in b_entry["sentence_ids"]]
    retries = 0

    for req_idx, group_sids in enumerate(request_groups):
        resp_obj = inlined[req_idx].get("response", {}) if req_idx < len(inlined) else {}
        gen_text = extract_text_from_candidate(resp_obj)
        req_usage = resp_obj.get("usageMetadata", {})
        grouped_sel = (
            parse_grouped_selection_json(gen_text, len(group_sids))
            if len(group_sids) > 1
            else {0: parse_selection_json(gen_text)}
        )

        for g_idx, sid in enumerate(group_sids):
            orig = record_lookup.get(sid)
            if not orig:
                continue
            ann = copy.deepcopy(orig)
            batch_sel = grouped_sel.get(g_idx, {})
            usage = dict(req_usage) if g_idx == 0 else {}

            amb_tokens = _ambiguous_tokens(ann)
            batch_valid = {
                str(t["index"])
                for t in amb_tokens
                if batch_sel.get(str(t["index"])) in _valid_candidate_ids(t)
            }
            final_sel = dict(batch_sel)
            if len(batch_valid) < len(amb_tokens):
                retries += 1
                final_sel, retry_usage = call_single_sentence_retry(
                    api_key, ann, batch_sel, model,
                    thinking_level=thinking_level,
                    thinking_budget=thinking_budget,
                )
                usage = merge_usage_metadata(usage, retry_usage)

            if usage:
                ann["llm_usage"] = usage

            sent_complete = True
            for t in amb_tokens:
                k = str(t["index"])
                cand_ids = [c["id"] for c in t.get("candidates", [])]
                chosen = final_sel.get(k)
                if chosen is not None and chosen in cand_ids:
                    t["selected_candidate_id"] = chosen
                    method_prefix = "llm_batch" if (k in batch_valid and batch_sel.get(k) == chosen) else "llm_retry"
                    t["selection_method"] = f"{method_prefix}_{model}"
                else:
                    t["selected_candidate_id"] = cand_ids[0] if cand_ids else 0
                    t["selection_method"] = "fallback_top"
                    sent_complete = False
                    print(f"    [WARN] Fallback used on {sid} token #{k} ({t.get('surface')})")

            ann["is_complete"] = sent_complete
            completed_out[sid] = ann
            if sent_complete and sid not in completed_ids:
                completed_ids.add(sid)
                registry["completed_sentence_ids"].append(sid)

    return retries


def _write_summary(
    summary_path: Path,
    candidates_path: Path,
    annotated_path: Path,
    slice_name: str,
    model: str,
    group_size: int,
    thinking_level: Optional[str],
    thinking_budget: Optional[int],
    records: List[Dict[str, Any]],
    completed_out: Dict[str, Dict[str, Any]],
    total_tokens: int,
    total_ambig_tokens: int,
    single_retry_count: int,
    elapsed_seconds: float,
) -> None:
    llm_resolved = 0
    fallbacks = 0
    for r in records:
        ann = completed_out.get(r["sentence_id"])
        if not ann:
            continue
        for t in _ambiguous_tokens(ann):
            if str(t.get("selection_method", "")).startswith("llm_"):
                llm_resolved += 1
            else:
                fallbacks += 1

    def sum_usage(key: str) -> int:
        return sum(r.get("llm_usage", {}).get(key, 0) for r in completed_out.values())

    prompt_tok = sum_usage("promptTokenCount")
    cached_tok = sum_usage("cachedContentTokenCount")
    cand_tok = sum_usage("candidatesTokenCount")
    thought_tok = sum_usage("thoughtsTokenCount")

    summary = {
        "slice_name": slice_name,
        "model": model,
        "group_size": group_size,
        "thinking_budget": thinking_budget,
        "thinking_level": thinking_level,
        "total_sentences": len(completed_out),
        "total_tokens": total_tokens,
        "total_ambiguous_tokens": total_ambig_tokens,
        "llm_disambiguated_tokens": llm_resolved,
        "fallback_tokens": fallbacks,
        "single_sentence_retries": single_retry_count,
        "llm_success_rate_pct": round(llm_resolved / max(1, total_ambig_tokens) * 100.0, 3),
        "usage": {
            "prompt_tokens": prompt_tok,
            "cached_tokens": cached_tok,
            "candidates_tokens": cand_tok,
            "thoughts_tokens": thought_tok,
            "total_tokens": prompt_tok + cand_tok + thought_tok,
        },
        "elapsed_seconds": round(elapsed_seconds, 1),
        "paths": {
            "candidates_jsonl": str(candidates_path),
            "annotated_jsonl": str(annotated_path),
        },
    }
    _atomic_write_text(summary_path, json.dumps(summary, indent=2, ensure_ascii=False))
    print(f"  [COMPLETE] {slice_name}: {llm_resolved:,}/{total_ambig_tokens:,} ambiguous tokens resolved "
          f"({summary['llm_success_rate_pct']}%)")
    print(f"  [OUTPUT]   Annotated JSONL: {annotated_path}")
    print(f"  [REPORT]   Summary JSON:    {summary_path}")


def process_single_slice(
    repo_root: Path,
    slices_dir: Optional[Path],
    output_dir: Path,
    pool: str,
    slice_name: str,
    api_key: str,
    model: str,
    thinking_level: Optional[str],
    thinking_budget: Optional[int],
    batch_size: int,
    max_active_batches: int,
    poll_interval: int,
    group_size: int = 5,
    limit: int = 0,
    extract_only: bool = False,
    dry_run: bool = False,
    export_zemberek_txt: bool = False,
) -> None:
    output_root = output_dir / pool
    candidates_path = output_root / "candidates" / f"{slice_name}_candidates.jsonl"
    registry_path = output_root / "registries" / f"{slice_name}_registry.json"
    annotated_path = output_root / "annotated" / f"{slice_name}_annotated.jsonl"
    summary_path = output_root / "reports" / f"{slice_name}_summary.json"

    for p in (candidates_path, registry_path, annotated_path, summary_path):
        p.parent.mkdir(parents=True, exist_ok=True)

    print(f"\n{'=' * 80}\n  SLICE: {slice_name}\n{'=' * 80}")
    ensure_candidates_jsonl(repo_root, slices_dir, output_dir, pool, candidates_path)

    records: List[Dict[str, Any]] = []
    with open(candidates_path, "r", encoding="utf-8") as f:
        for idx, line in enumerate(f):
            if limit > 0 and idx >= limit:
                break
            line = line.strip()
            if line:
                records.append(json.loads(line))

    total_sentences = len(records)
    total_tokens = sum(len(r.get("tokens", [])) for r in records)
    total_ambig_tokens = sum(len(_ambiguous_tokens(r)) for r in records)
    print(f"  [LOADED] {total_sentences:,} sentences | {total_tokens:,} total tokens | {total_ambig_tokens:,} ambiguous tokens")

    if extract_only:
        print(f"  [EXTRACT-ONLY] Candidate extraction complete for {slice_name}.")
        return
    if dry_run:
        _print_dry_run(slice_name, records, model, thinking_level, thinking_budget, group_size)
        return
    if requests is None:
        raise RuntimeError("The 'requests' package is required to call the Gemini API (pip install -r requirements.txt).")
    if not api_key:
        raise ValueError("GEMINI_API_KEY or GOOGLE_API_KEY environment variable is required.")

    registry = load_registry(registry_path)
    completed_out: Dict[str, Dict[str, Any]] = {}
    if annotated_path.is_file():
        with open(annotated_path, "r", encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if line:
                    obj = json.loads(line)
                    completed_out[obj["sentence_id"]] = obj

    completed_ids = {
        sid for sid, obj in completed_out.items()
        if all(str(t.get("selection_method", "")).startswith("llm_") for t in _ambiguous_tokens(obj))
    }

    short_circuited = False
    for r in records:
        sid = r["sentence_id"]
        if sid not in completed_ids and not _ambiguous_tokens(r):
            ann = copy.deepcopy(r)
            ann["is_complete"] = True
            completed_out[sid] = ann
            completed_ids.add(sid)
            short_circuited = True

    registry["completed_sentence_ids"] = sorted(completed_ids)
    if short_circuited:
        _write_annotated_jsonl(annotated_path, records, completed_out)
        save_registry(registry_path, registry)

    enqueued_ids = set(completed_ids)
    for b in registry.get("batches", []):
        if b.get("state") not in TERMINAL_BATCH_STATES:
            enqueued_ids.update(b.get("sentence_ids", []))

    pending = [(idx, r) for idx, r in enumerate(records) if r["sentence_id"] not in enqueued_ids]
    unsubmitted_chunks: List[Tuple[int, List[Dict[str, Any]]]] = [
        (pending[i][0], [r for _, r in pending[i:i + batch_size]])
        for i in range(0, len(pending), batch_size)
    ]

    record_lookup = {r["sentence_id"]: r for r in records}
    batch_retry_counts: Dict[str, int] = {}
    chunk_ptr = 0
    consecutive_submit_failures = 0
    single_retry_count = 0
    start_time = time.time()
    submit_url = f"{API_BASE}/models/{model}:batchGenerateContent"

    while True:
        active_batches = [
            b for b in registry.get("batches", [])
            if b.get("state") not in TERMINAL_BATCH_STATES
        ]

        while len(active_batches) < max_active_batches and chunk_ptr < len(unsubmitted_chunks):
            s_idx, chunk_recs = unsubmitted_chunks[chunk_ptr]
            display_name = f"{slice_name}_{s_idx}_{s_idx + len(chunk_recs) - 1}_{int(time.time())}"
            payload, request_groups = build_batch_payload(
                chunk_recs, display_name,
                thinking_level=thinking_level,
                thinking_budget=thinking_budget,
                group_size=group_size,
            )
            print(
                f"  [BATCH SUBMIT] {display_name} ({len(chunk_recs)} sentences in "
                f"{len(request_groups)} requests, group_size={group_size}, model={model})..."
            )
            try:
                resp = _request_json("POST", submit_url, api_key, f"submit {display_name}", payload=payload)
            except GeminiApiError as e:
                if not e.retryable:
                    raise
                consecutive_submit_failures += 1
                print(f"    [WARN] Transient submit failure ({consecutive_submit_failures}/{MAX_CONSECUTIVE_SUBMIT_FAILURES}): {e}")
                if consecutive_submit_failures >= MAX_CONSECUTIVE_SUBMIT_FAILURES:
                    raise
                break

            consecutive_submit_failures = 0
            chunk_ptr += 1
            batch_id = resp.get("name")
            print(f"    -> Enqueued: {batch_id}")

            b_entry = {
                "name": batch_id,
                "displayName": display_name,
                "start_idx": s_idx,
                "count": len(chunk_recs),
                "group_size": group_size,
                "sentence_ids": [r["sentence_id"] for r in chunk_recs],
                "request_groups": request_groups,
                "state": "BATCH_STATE_PENDING",
                "create_time": time.time(),
            }
            registry["batches"].append(b_entry)
            active_batches.append(b_entry)
            save_registry(registry_path, registry)
            time.sleep(1.0)

        for b_entry in active_batches:
            b_name = b_entry["name"]
            try:
                status_data = _request_json("GET", f"{API_BASE}/{b_name}", api_key, f"poll {b_name}")
            except GeminiApiError as e:
                if not e.retryable:
                    raise
                print(f"  [WARN] Error polling batch {b_name}: {e}")
                continue

            state = status_data.get("metadata", {}).get("state", "UNKNOWN")
            b_entry["state"] = state
            b_stats = status_data.get("metadata", {}).get("batchStats", {})
            print(f"  [{time.strftime('%H:%M:%S')}] {b_entry.get('displayName')} ({b_name}): state={state} stats={b_stats}")

            if state == "BATCH_STATE_SUCCEEDED":
                single_retry_count += _apply_batch_results(
                    b_entry, status_data, record_lookup, completed_out, completed_ids,
                    registry, api_key, model, thinking_level, thinking_budget,
                )
                _write_annotated_jsonl(annotated_path, records, completed_out)
                save_registry(registry_path, registry)
                print(f"    -> Saved {len(completed_out):,}/{total_sentences:,} annotated sentences to {annotated_path}")
            elif state in FAILED_BATCH_STATES:
                print(f"    [WARN] Batch {b_name} terminated with state={state}")
                retry_recs = []
                for sid in b_entry.get("sentence_ids", []):
                    if sid not in completed_ids and sid in record_lookup:
                        cnt = batch_retry_counts.get(sid, 0)
                        if cnt < MAX_FAILED_BATCH_RETRIES:
                            batch_retry_counts[sid] = cnt + 1
                            retry_recs.append(record_lookup[sid])
                if retry_recs:
                    print(f"    [RE-QUEUE] Re-enqueueing {len(retry_recs)} sentences from failed batch {b_name}")
                    unsubmitted_chunks.append((b_entry.get("start_idx", 0), retry_recs))
                save_registry(registry_path, registry)

        still_active = any(b.get("state") not in TERMINAL_BATCH_STATES for b in registry.get("batches", []))
        if not still_active and chunk_ptr >= len(unsubmitted_chunks):
            break
        time.sleep(poll_interval)

    if export_zemberek_txt:
        if not annotated_path.is_file():
            _write_annotated_jsonl(annotated_path, records, completed_out)
        export_to_zemberek_native_txt(annotated_path, annotated_path.parent / f"{slice_name}.zemberek.txt")

    _write_summary(
        summary_path, candidates_path, annotated_path,
        slice_name, model, group_size, thinking_level, thinking_budget,
        records, completed_out, total_tokens, total_ambig_tokens,
        single_retry_count, time.time() - start_time,
    )


# ==============================================================================
# 5. CLI ENTRY POINT
# ==============================================================================

def parse_slice_numbers(spec: str) -> List[int]:
    """Parses slice range specifications like '1', '1-5', or '1,3,5-8'."""
    nums: List[int] = []
    for part in spec.split(","):
        part = part.strip()
        if not part:
            continue
        if "-" in part:
            a, b = part.split("-", 1)
            nums.extend(range(int(a), int(b) + 1))
        else:
            nums.append(int(part))
    return sorted(set(nums))


def _find_repo_root() -> Path:
    script_dir = Path(__file__).resolve().parent
    try:
        out = subprocess.check_output(
            ["git", "-C", str(script_dir), "rev-parse", "--show-toplevel"],
            stderr=subprocess.DEVNULL,
            text=True,
        ).strip()
        if out:
            return Path(out)
    except (OSError, subprocess.SubprocessError):
        pass
    return script_dir.parent.parent


def main() -> None:
    repo_root = _find_repo_root()
    for env_cand in (Path(".env"), Path(".env.local"), repo_root / ".env"):
        load_env(env_cand)

    parser = argparse.ArgumentParser(
        description="Zemberek morphological disambiguation slice annotator via the Gemini Batch API (lean prompt)."
    )
    parser.add_argument(
        "--model", required=True,
        help="Gemini model identifier for Batch API (required, no default)."
    )
    parser.add_argument(
        "--slices-dir", default=None,
        help="Root directory containing test_slices/ and train_slices/ (required unless --input-file is set)."
    )
    parser.add_argument(
        "--output-dir", required=True,
        help="Output root directory for candidates, registries, annotated JSONLs, and reports (required)."
    )
    parser.add_argument(
        "--pool", choices=["test", "train"], default="test",
        help="Slice pool to process ('test' or 'train', default: test)."
    )
    parser.add_argument(
        "--slices", default="1",
        help="Slice index or range, e.g. '1', '1-5', '1,2,10' (default: '1')."
    )
    parser.add_argument(
        "--input-file", default=None,
        help="Optional explicit path to a single slice .txt file (overrides --slices)."
    )
    parser.add_argument(
        "--reasoning", choices=["low", "medium", "high"], default="medium",
        help="Default thinking level when neither --thinking-level nor --thinking-budget is set (default: medium)."
    )
    parser.add_argument(
        "--thinking-level", type=str.upper, choices=["LOW", "MEDIUM", "HIGH", "XHIGH"], default=None,
        help="Explicit Gemini API thinkingLevel (LOW, MEDIUM, HIGH, XHIGH)."
    )
    parser.add_argument(
        "--thinking-budget", type=int, default=None,
        help="Explicit numeric Gemini API thinkingBudget (alternative to --thinking-level)."
    )
    parser.add_argument(
        "--batch-size", type=int, default=500,
        help="Sentences per Batch API job (default: 500)."
    )
    parser.add_argument(
        "--group-size", type=int, default=5,
        help="Independent sentences packed per Batch API request ([S0]..[S{G-1}], default: 5)."
    )
    parser.add_argument(
        "--max-active-batches", type=int, default=4,
        help="Maximum concurrent Batch API jobs in flight (default: 4)."
    )
    parser.add_argument(
        "--poll-interval", type=int, default=15,
        help="Seconds between Batch API status checks (default: 15)."
    )
    parser.add_argument(
        "--limit", type=int, default=0,
        help="Optional limit on sentences per slice (0 = all)."
    )
    parser.add_argument(
        "--extract-only", action="store_true",
        help="Only run Stage 1 (Java candidate extraction to JSONL) without calling the LLM."
    )
    parser.add_argument(
        "--dry-run", action="store_true",
        help="Print a sample prompt and payload size estimates without calling the API."
    )
    parser.add_argument(
        "--export-zemberek-txt", action="store_true",
        help="Also export Zemberek's native S:<sentence> .zemberek.txt training format."
    )
    args = parser.parse_args()

    if not args.input_file and not args.slices_dir:
        parser.error("--slices-dir is required unless --input-file is provided.")
    if args.group_size < 1:
        parser.error("--group-size must be >= 1.")
    if args.batch_size < 1:
        parser.error("--batch-size must be >= 1.")
    if args.max_active_batches < 1:
        parser.error("--max-active-batches must be >= 1.")
    if args.thinking_level is not None and args.thinking_budget is not None:
        parser.error("Specify at most one of --thinking-level or --thinking-budget.")

    thinking_level = args.thinking_level
    thinking_budget = args.thinking_budget
    if thinking_level is None and thinking_budget is None:
        thinking_level = args.reasoning.upper()

    api_key = (
        os.environ.get("GEMINI_API_KEY")
        or os.environ.get("GOOGLE_API_KEY")
        or ""
    ).strip().strip("'").strip('"')

    slices_dir = Path(args.slices_dir).expanduser() if args.slices_dir else None
    output_dir = Path(args.output_dir).expanduser()

    if args.input_file:
        target_names = [Path(args.input_file).expanduser().resolve().stem]
    else:
        prefix = "test_slice" if args.pool == "test" else "train_slice"
        target_names = [f"{prefix}_{num:03d}" for num in parse_slice_numbers(args.slices)]

    for sname in target_names:
        process_single_slice(
            repo_root=repo_root,
            slices_dir=slices_dir,
            output_dir=output_dir,
            pool=args.pool,
            slice_name=sname,
            api_key=api_key,
            model=args.model,
            thinking_level=thinking_level,
            thinking_budget=thinking_budget,
            batch_size=args.batch_size,
            max_active_batches=args.max_active_batches,
            poll_interval=args.poll_interval,
            group_size=args.group_size,
            limit=args.limit,
            extract_only=args.extract_only,
            dry_run=args.dry_run,
            export_zemberek_txt=args.export_zemberek_txt,
        )


if __name__ == "__main__":
    main()
