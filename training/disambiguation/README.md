# Morphological Disambiguation Data & Training Pipeline

End-to-end pipeline for creating training/evaluation datasets and retraining `FastPerceptronAmbiguityResolver` models (used for `model_15k_v25.bin`).

```text
raw .txt ──▶ run.sh refine ──▶ refined .txt ──▶ run.sh select ──▶ *_slice_XXX.txt
                                                                       │
model.bin ◀── run.sh train ◀── *.zemberek.txt ◀── annotate_slices_batch.py ◀── run.sh candidates
```

## Prerequisites

- **Java 21+** and **Maven 3.8+** (`run.sh` compiles `zemberek-training` and caches its runtime classpath under `training/target/pipeline.classpath` automatically).
- **Python 3.9+** with `requests` (only required for Gemini API calls in Stage 4):
  ```bash
  pip install -r training/disambiguation/requirements.txt
  ```
- **`GEMINI_API_KEY`** (or `GOOGLE_API_KEY`) exported in your shell or placed in `.env` (loaded via `setdefault`, never overriding shell variables).

All file paths and `--model` are **required** (no default paths or default model IDs).

## Stages

### 1. Refine raw corpora (`RefineCorpus`)
Splits paragraphs into sentences and keeps length-bounded, 100%-parseable (`0-Unk`) Turkish sentences (automatically skipping `[`-prefixed surface tokens that conflict with `DataSet.load()`):
```bash
./training/disambiguation/run.sh refine \
  --inputDir /path/to/raw_corpora \
  --outputDir /path/to/refined \
  --minWords 7 --maxWords 15 --threads 16 \
  --reportOut /path/to/refined/corpus_refinement_report.md
```

### 2. Select unbiased test & diverse train slices (`SentenceSelector`)
Draws unbiased domain-stratified random test slices (`test_slices/test_slice_XXX.txt`) and lazy-greedy `(signature, lemma)` diverse training slices (`train_slices/train_slice_XXX.txt`) with an exact-hash + normalized 4-gram shingle firewall (`-Xmx4g` default heap). Use `--excludeShinglesFrom` to also firewall against previously created slices:
```bash
./training/disambiguation/run.sh select \
  --inputDir /path/to/refined \
  --outputDir /path/to/selected_slices \
  --numTestSlices 1 --numTrainSlices 10 --sliceSize 1000 \
  --excludeShinglesFrom /path/to/existing_slices \
  --summaryOut /path/to/selected_slices/selection_summary.json
```

### 3. Extract Zemberek candidate parses (`SliceCandidateGenerator`)
Exports minimal `*_candidates.jsonl` files (`sentence_id`, `text`, and `tokens[].{index, surface, is_ambiguous, selected_candidate_id, candidates[].{id, zemberek_key}}` using native `SingleAnalysis.formatLong()` strings). *(Stage 4 invokes this automatically if `*_candidates.jsonl` is missing.)*
```bash
./training/disambiguation/run.sh candidates \
  --slicesDir /path/to/selected_slices \
  --outputDir /path/to/annotated_slices \
  --pool all --threads 16
```

### 4. Annotate slices via Gemini Batch API (`annotate_slices_batch.py`)
Uses the lean Zemberek convention tie-break prompt, deduplicates byte-identical homograph candidates, packs `--group-size 5` independent sentences per Batch API request (`x-goog-api-key` header), checkpoints progress in `*_registry.json` for crash-safe resume, retries any incomplete sentence individually via `:generateContent`, and optionally exports Zemberek's native `.zemberek.txt` format (`*` marking the selected parse whenever a token has `>1` raw candidate).

Preview prompt & payload sizes without calling the API:
```bash
python3 training/disambiguation/annotate_slices_batch.py \
  --model <gemini-model-id> \
  --pool train --slices 1 \
  --slices-dir /path/to/selected_slices \
  --output-dir /path/to/annotated_slices \
  --dry-run --limit 5
```

Run batch annotation and export `.zemberek.txt`:
```bash
export GEMINI_API_KEY="..."
python3 training/disambiguation/annotate_slices_batch.py \
  --model <gemini-model-id> \
  --group-size 5 \
  --pool train --slices 1-5 \
  --slices-dir /path/to/selected_slices \
  --output-dir /path/to/annotated_slices \
  --export-zemberek-txt
```

`--thinking-level` defaults to `MEDIUM` unless `--thinking-budget <tokens>` is passed (for models that take a numeric thinking budget).

### 5. Train `FastPerceptronAmbiguityResolver` (`TrainFastAmbiguityModel`)
Concatenate annotated training slices (`cat train_slice_*.zemberek.txt > train_all.zemberek.txt`) and run:
```bash
./training/disambiguation/run.sh train \
  --train /path/to/train_all.zemberek.txt \
  --dev /path/to/test_slice_001.zemberek.txt \
  --output /path/to/model.bin \
  --iterations 7 --pruneWeight 0.35
```

## Notes
- **Override JVM heap:** `JAVA_OPTS="-Xmx8g" ./training/disambiguation/run.sh select ...` (defaults to `-Xmx4g` for `select`, `-Xmx8g` for `refine`/`candidates`/`train`).
- **Bracket-prefixed tokens:** `FastPerceptronAmbiguityResolverTrainer.DataSet.load()` treats lines beginning with `[` as candidate analysis lines for the preceding token. `RefineCorpus` and `SentenceSelector` reject these automatically; also avoid them if supplying custom `.zemberek.txt` files directly.
- **Stage help:** `./training/disambiguation/run.sh <stage> --help` or `python3 training/disambiguation/annotate_slices_batch.py --help`.
