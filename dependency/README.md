# Turkish Dependency Parsing (`zemberek-dependency`)

`zemberek-dependency` provides zero-external-dependency, pure-Java Universal Dependencies v2 (`UD_Turkish-BOUN`) syntactic dependency parsing on top of Zemberek's morphological analyzer, disambiguator, and `ConlluFormatter`.

## Architecture (`ZDEP` v1)

```text
Input Sentence
  -> TurkishMorphology.analyzeAndDisambiguate
  -> ConlluFormatter.projectSentence (MWT splitting + LEMMA + UPOS + XPOS + FEATS)
  -> [LemmaEmb ; CharCNN ; UposEmb ; XposEmb ; MeanFeatEmb] -> Linear + LayerNorm + ReLU
  -> 2-layer Bidirectional GRU
  -> Deep Biaffine Arc Scorer (Dozat & Manning 2017) -> Exact Single-Root Chu-Liu/Edmonds MST
  -> Deep Biaffine Label Scorer on winning arcs
  -> DependencyTree (Java API + 10-column CoNLL-U v2)
```

- **Bundled Default Model (`dep_boun_medium_int8.bin.gz`):** `4.21 MB` INT8-quantized model distilled from a `BERTurk` (`dbmdz/bert-base-turkish-cased`) Deep Biaffine teacher over `UD_Turkish-BOUN` + 78k diverse Turkish sentences (Wikipedia, Turkish C4 web/news/essays, and raw texts from public Turkish UD treebanks).
- **Non-Projective Exact Decoding:** `ChuLiuEdmonds.decodeSingleRoot` guarantees cycle-free, single-root trees and natively handles Turkish non-projective word order.
- **Pure-Java FMA Inference:** Compute matrices unpack once on load (`~107 ms`) with 4-way unrolled `Math.fma` dot products and `ThreadLocal` scratch buffers for thread-safe, low-GC execution.

## Benchmark (`UD_Turkish-BOUN` Test, 979 sents / 12,210 tokens)

| Model | Disk Size | Runtime | Test UAS | Test LAS | Root Acc | Exact Sent |
| :--- | :---: | :--- | :---: | :---: | :---: | :---: |
| Supervised Baseline (`medium`) | `2.70 MB` | Pure Java (0 deps) | `76.18%` | `67.84%` | `84.68%` | `18.28%` |
| **Bundled Default (`dep_boun_medium_int8`)** | **`4.21 MB`** | **Pure Java (0 deps)** | **`80.54%`** | **`73.26%`** | **`87.84%`** | **`23.39%`** |
| BERTurk Teacher (reference) | `445 MB` | PyTorch GPU | `82.96%` | `75.65%` | — | — |

## Usage

```java
TurkishMorphology morphology = TurkishMorphology.createWithDefaults();
TurkishDependencyParser parser = TurkishDependencyParser.createWithDefaults(morphology);
// Or load a custom external model:
// TurkishDependencyParser parser = TurkishDependencyParser.fromModelFile(morphology, Paths.get("/path/to/model.bin.gz"));

DependencyTree tree = parser.parse(
    "Prof. Dr. Fethi Bey saat 14.30'da Türkiye'ye döndü.");

for (DependencyNode node : tree.getNodes()) {
  System.out.printf("%d\t%s\t%s\t%s\t%d\t%s%n",
      node.id(), node.form(), node.lemma(), node.upos(), node.headId(), node.deprel());
}

// Direct 10-column CoNLL-U v2 output (with MWT lines & HEAD/DEPREL populated):
System.out.println(tree.toConllu());
```

## Training & Google Colab / Kaggle Pipeline

Reproducible PyTorch training, `BERTurk` / `ConvBERT-Turkish` teacher–student distillation, INT8 `ZDEP` export, and a ready-to-run Colab/Kaggle notebook live under [`experiment/scripts/dependency/`](../experiment/scripts/dependency/):

- `model_zdep.py` — PyTorch `ZdepBiaffineParser` matching `BiaffineDependencyModel.java` + `ZDEP` v1 exporter.
- `train_student.py` — Supervised & distilled student trainer (`compact`, `medium`, `large` presets + `--resume`).
- `train_teacher_distill.py` — `BERTurk` / `ConvBERT-Turkish` Deep Biaffine teacher trainer & confidence-filtered silver CoNLL-U generator.
- `Zemberek_Turkish_Dependency_Colab.ipynb` — Turnkey Colab / Kaggle notebook.
