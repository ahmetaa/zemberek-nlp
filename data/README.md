# Reference Data Fixtures (`data/`)

This directory contains small, static reference lists and historical text fixtures used by manual tests and legacy scripts.

- **Shipped runtime models (`.bin`, `.slm`, `.bin.gz`)** do **not** live here — they are bundled inside each module's `src/main/resources/` directory (for example, `morphology/src/main/resources/tr/ambiguity/model_15k_v25.bin`).
- **Large training/evaluation corpora** are stored externally and passed explicitly via CLI flags rather than committed to git.

## Contents

- `zemberek-oflazer/oflazer-zemberek-parsed.txt.gz` — Historical Oflazer/Zemberek reference parse list (used by manual `@Ignore`d tests `CoverageTest` and `TurkishSpellCheckerTest`).
- `ambiguity/zemberek-ambigious-words.txt` — Historical ambiguous word list referenced by legacy `experiment` utilities.
- `vocabulary/words-with-circumflex*.txt` — Circumflex vocabulary word lists.
- `gold/gold1.txt`, `frequent-failed-words.txt` — Legacy reference text lists.
