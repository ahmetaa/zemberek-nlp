# Turkish Named Entity Recognition (`zemberek-ner`)

`zemberek-ner` provides a ready-to-use, fast, zero-external-dependency Named Entity Recognizer for Turkish in pure Java, backed by a bundled neural IDCNN-CRF model (`ZNER` v1) and a deterministic structured entity layer.

## Quick Start

```java
TurkishMorphology morphology = TurkishMorphology.createWithDefaults();
TurkishNer ner = TurkishNer.createWithDefaults(morphology);

EntityRecognitionResult result = ner.recognize(
    "Prof. Dr. Cahit Arf, 15 Ekim 1962'de ODTÜ'de 500 TL burs duyurdu.");

for (EntitySpan entity : result.entities()) {
  System.out.printf("%-8s %-24s (conf=%.2f, %s)%n",
      entity.type(), entity.text(), entity.confidence(),
      entity.structured() ? "structured" : "neural");
}
```

Output:

```text
PER      Cahit Arf                (conf=0.90, neural)
DATE     15 Ekim 1962'de          (conf=1.00, structured)
ORG      ODTÜ'de                  (conf=0.95, neural)
MONEY    500 TL                   (conf=1.00, structured)
```

See [`RecognizeEntities.java`](../examples/src/main/java/zemberek/examples/ner/RecognizeEntities.java) for a runnable example.

---

## Bundled Default Model

| Property | Value |
|---|---|
| **Resource Path** | `/ner/tr/ner_tr_medium_int8.bin` |
| **Architecture** | `ZNER` v1 IDCNN-CRF (`medium`: `hidden=224`, 6 dilated residual conv layers `[1,2,4,1,2,4]`, CharCNN `k=2,3,4`, BIOES CRF) |
| **Distillation Recipe** | Distilled from `savasy/bert-base-turkish-ner-cased` (Milliyet news NER) over clean Turkish sentences |
| **Model Size** | **4.55 MB** uncompressed INT8 (**~4.07 MB** compressed in JAR) |
| **Load Time** | ~240 ms |
| **Entity Types (9 total)** | Neural: `PER`, `ORG`, `LOC` · Structured: `DATE`, `TIME`, `MONEY`, `PERCENT`, `URL`, `EMAIL` |
| **Accuracy (held-out natural Turkish dev)** | **92.23% micro-F1** / **90.29% macro-F1** |
| **End-to-End CPU Throughput** | **~5,460 tokens/sec** (~455 sentences/sec) single-threaded including full `TurkishMorphology` analysis + disambiguation + IDCNN-CRF + structured detection |

---

## Hybrid Neural + Structured Architecture (`ZNER` v1)

Zemberek combines two complementary layers behind [`TurkishNer`](src/main/java/zemberek/ner/TurkishNer.java):

1. **Neural Semantic Entity Recognizer (`IdcnnCrfNerModel`, `ZNER` v1):**
   - **Morphology-aware token features (`NerFeatureExtractor`)** extracted identically at training alignment and Java inference via `TurkishTokenizer` and `TurkishMorphology`:
     - Lowercased lemma & surface word embeddings
     - Original-case multi-scale Character CNN (`k = 2, 3, 4`) capturing Turkish apostrophe/suffix boundaries (`Ankara'da`, `TBMM'de`, `iPhone`)
     - 12-way Turkish orthographic shape embedding (`TITLE`, `TITLE_APOS`, `ALL_CAPS`, `ALL_CAPS_APOS`, `MIXED_CASE`, `ALNUM`, ...)
     - Disambiguated `PrimaryPos`, `SecondaryPos`, and nominal `Case` (`Nom`, `Dat`, `Loc`, `Abl`, `Gen`, `Acc`, `Ins`, `Equ`) embeddings
     - 4-bit lexicon-hint bitmask (`APOSTROPHE`, `KNOWN_PROPER`, `KNOWN_ABBR`, `UNKNOWN_OR_RUNTIME`)
   - **Iterated Dilated 1D Residual Convolutional Network (IDCNN):** stacked residual dilated convolution layers (`k = 3`, `dilations = [1, 2, 4, 1, 2, 4]`, receptive field 29 tokens) accelerated with HotSpot C2 auto-vectorized SIMD `TransposedFloatMatrix` (`saxpy4`) kernels in `zemberek.core.math.QuantizedMatrix`.
   - **Exact Linear-Chain BIOES/BIO CRF (`BioesViterbiCrf`):** guarantees structurally valid entity spans and outputs softmax-calibrated confidence scores.
   - **Thread-safe & zero external runtime dependencies:** immutable model weights with `ThreadLocal` scratch buffers and primitive open-addressed vocab maps (`UIntValueMap` + `int[1024]` / `IntIntMap`).

2. **Deterministic Structured Entity Layer (`StructuredEntityDetector`):**
   - Zero-regex character scanner detecting `DATE`, `TIME`, `MONEY`, `PERCENT`, `URL`, and `EMAIL` directly from Zemberek's tokenizer and Turkish calendar/currency patterns.
   - Smart overlap merging preserves multi-word neural semantic entities (for example, `29 Mayıs Üniversitesi` stays `ORG`, while standalone `29 Mayıs 1453` is tagged `DATE`).

### Additional Usage Options

```java
// Split and recognize every sentence in a paragraph/document
List<EntityRecognitionResult> sentences = ner.recognizeParagraph(paragraph);

// Disable structured entities (e.g. for pure neural CoNLL evaluation)
TurkishNer neuralOnly = ner.withStructuredEntities(false);

// Load a custom trained ZNER model (.bin or .bin.gz)
TurkishNer custom = TurkishNer.fromModelFile(morphology, Paths.get("my_ner_int8.bin.gz"));

// Structured entities only (DATE, TIME, MONEY, PERCENT, URL, EMAIL) without loading a neural model
TurkishNer structured = TurkishNer.structuredOnly(morphology);

// Interoperability with legacy NerSentence / NamedEntity consumers
NerSentence legacy = ner.findNamedEntities(sentence);
```

---

## Training & Distilling Custom `ZNER` Models (PyTorch / Google Colab)

A complete reproducible training, teacher-student distillation (Milliyet BERTurk, WikiANN BERTurk, or 7-type GLiNER), and bit-exact Java parity verification pipeline is located in `experiment/scripts/ner/`:

- **Turnkey Colab / Kaggle Notebook:** [`experiment/scripts/ner/Zemberek_Turkish_NER_Colab.ipynb`](../experiment/scripts/ner/Zemberek_Turkish_NER_Colab.ipynb)
- **Feature Aligner (Java):** [`ZemberekNerAligner.java`](../experiment/src/main/java/zemberek/ner/ZemberekNerAligner.java)
- **Model & Binary Exporter (Python):** [`model_zner.py`](../experiment/scripts/ner/model_zner.py) (`compact`, `medium`, `large` presets)
- **Teacher Distillation (Python):** [`train_ner_teacher_distill.py`](../experiment/scripts/ner/train_ner_teacher_distill.py)
- **Student Trainer (Python):** [`train_ner_student.py`](../experiment/scripts/ner/train_ner_student.py)
- **Pure-Java Evaluator & Parity Check:** [`EvaluateNerModel.java`](../experiment/src/main/java/zemberek/ner/EvaluateNerModel.java)

---

## Legacy Averaged Perceptron NER (`PerceptronNer`)

The original `PerceptronNer` / `PerceptronNerTrainer` / `NerDataSet` API remains supported for backwards compatibility.

### Data Annotation Styles (`NerDataSet.AnnotationStyle`)

- **Bracket:** `[ORG Enerji Verimliliği Merkezi] kurucu başkanı [PER Bülent Yeşilata] , [LOC Ankara'da] bir toplantıya katıldı .`
- **OpenNLP:** `<START:ORG> Enerji Verimliliği Merkezi <END> kurucu başkanı <START:PER> Bülent Yeşilata <END> , <START:LOC> Ankara'da <END> bir toplantıya katıldı .`
- **Enamex:** `<b_enamex TYPE="ORG">Enerji Verimliliği Merkezi<e_enamex> kurucu başkanı <b_enamex TYPE="PER">Bülent Yeşilata<e_enamex> , <b_enamex TYPE="LOC">Ankara'da<e_enamex> bir toplantıya katıldı .`

### Training & Evaluation (Legacy CLI)

```bash
java -jar zemberek-full.jar TrainNerModel -s ENAMEX -t NE-enamex.train.txt -o test-model
java -jar zemberek-full.jar EvaluateNer -s ENAMEX -r NE-enamex.test.txt -m test-model/model
```
