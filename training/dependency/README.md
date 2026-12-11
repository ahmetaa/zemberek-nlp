# Dependency Tree Salvage & Repair Pipeline

Pipeline for generating high-purity ("Platinum") `UD_Turkish-BOUN` training trees by pre-parsing raw Turkish slices with Zemberek, selecting active-uncertainty candidates, and auditing/surgically patching them via the Gemini Batch API.

```text
raw .txt -> run.sh refine -> run.sh select -> run.sh candidates -> salvage_trees_batch.py -> platinum_salvaged.conllu
```

## Prerequisites

- Java 21+ and Maven 3.8+ (`run.sh` builds `zemberek-training` and caches its runtime classpath automatically).
- Python 3.9+ with `requests` (only required for live Gemini API calls):
  ```bash
  pip install -r training/dependency/requirements.txt
  ```
- `GEMINI_API_KEY` (or `GOOGLE_API_KEY`) exported in your shell or `.env`.

## Stages

### 1. Refine & Select Slices (`RefineCorpus` + `SentenceSelector`)
```bash
./training/dependency/run.sh refine \
  --inputDir work/raw_corpora --outputDir work/refined_5_14 \
  --minWords 5 --maxWords 14 --threads 16 \
  --reportOut work/refined_5_14/refinement_report.md

./training/dependency/run.sh select \
  --inputDir work/refined_5_14 --outputDir work/selected_slices \
  --numTestSlices 1 --numTrainSlices 30 --sliceSize 1000 \
  --excludeShinglesFrom work/firewall_holdouts \
  --summaryOut work/selected_slices/selection_summary.json
```

### 2. Pre-Parse & Export Active-Uncertainty Candidates (`DependencySliceCandidateExporter`)
```bash
./training/dependency/run.sh candidates \
  --slicesDir work/selected_slices --outputDir work/dep_candidates \
  --pool train --threads 16
```

### 3. Dry-Run & Phase 4 Calibration Gate (`salvage_trees_batch.py`)
Preview prompts and verify the static `>= 4,096`-token `systemInstruction` prefix for Gemini implicit caching:
```bash
python3 training/dependency/salvage_trees_batch.py \
  --model <gemini-model-id> \
  --candidates-dir work/dep_candidates \
  --fewshot-bank work/aligned/boun_train.aligned.conllu \
  --output-dir work/dry_run --dry-run --limit 10
```

Run 200-sentence `boun_dev` calibration before any full batch job (gates: salvage rate `>= 35%`, content LAS `>= 93.0%`, net patch delta `>= +8.0 LAS`, false-damage rate `<= 8.0%`):
```bash
python3 training/dependency/salvage_trees_batch.py --calibrate \
  --model <gemini-model-id> --thinking-level MEDIUM --mode full \
  --gold-dev work/aligned/boun_dev.aligned.conllu \
  --fewshot-bank work/aligned/boun_train.aligned.conllu \
  --limit 200 --output-dir work/calib_dev
```

### 4. Batch Salvage (Full Mode or Frugal A/B Tie-Break Mode)
```bash
# Full-tree audit (ACCEPT / PATCH <= 2 / REJECT)
python3 training/dependency/salvage_trees_batch.py \
  --model <gemini-model-id> --mode full --thinking-level MEDIUM \
  --group-size 5 --batch-size 250 --max-active-batches 2 \
  --candidates-dir work/dep_candidates \
  --fewshot-bank work/aligned/boun_train.aligned.conllu \
  --output-dir work/platinum_full

# Frugal single-token A/B tie-breaker (teacher splits)
python3 training/dependency/salvage_trees_batch.py \
  --model <gemini-model-id> --mode tiebreak --thinking-level LOW \
  --group-size 20 --candidates-dir work/teacher_splits \
  --fewshot-bank work/aligned/boun_train.aligned.conllu \
  --output-dir work/platinum_tiebreak
```

## Tests

```bash
mvn -B test -pl dependency,training
python3 -m unittest discover -s training/dependency -p 'test_*.py' -v
```
