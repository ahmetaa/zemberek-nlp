# Zemberek Training Pipelines (`zemberek-training`)

Self-contained data preparation, annotation, and training pipelines for Zemberek models.

This module is built by the root Maven reactor for compile-time safety, but is **excluded** from `zemberek-all` (`zemberek-full.jar`) and published runtime dependency bundles.

## Pipelines

- **[`disambiguation/`](disambiguation/README.md)** — Corpus refinement, unbiased test & diverse train slice selection, minimal candidate extraction, Gemini Batch API annotation (lean prompt), and `FastPerceptronAmbiguityResolver` training.

## Conventions

- No hardcoded local paths or default datasets — pass input and output directories explicitly on the CLI.
- No large corpora or trained `.bin` models committed here (shipped runtime models live under `<module>/src/main/resources/`).
- No default external LLM model IDs — always pass `--model` explicitly.
