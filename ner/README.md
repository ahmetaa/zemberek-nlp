# Turkish Named Entity Recognition (`zemberek-ner`)

`zemberek-ner` provides fast, zero-external-dependency Named Entity Recognition for Turkish in pure Java.

## Hybrid Neural + Structured Architecture (`ZNER` v1)

Zemberek combines two complementary layers behind a single [`TurkishNer`](src/main/java/zemberek/ner/TurkishNer.java) API:

1. **Neural Semantic Entity Recognizer (`IdcnnCrfNerModel`, `ZNER` v1):**
   - **Morphology-aware token features (`NerFeatureExtractor`)** extracted identically at training and inference time via `TurkishTokenizer` and `TurkishMorphology`:
     - Lowercased lemma & surface word embeddings
     - Original-case multi-scale Character CNN (`k = 2, 3, 4`) capturing Turkish apostrophe/suffix boundaries (`Ankara'da`, `TBMM'de`, `iPhone`)
     - 12-way Turkish orthographic shape embedding (`TITLE`, `TITLE_APOS`, `ALL_CAPS`, `ALL_CAPS_APOS`, `MIXED_CASE`, `ALNUM`, ...)
     - Disambiguated `PrimaryPos`, `SecondaryPos`, and nominal `Case` (`Nom`, `Dat`, `Loc`, `Abl`, `Gen`, `Acc`, `Ins`, `Equ`) embeddings
     - 4-bit lexicon-hint bitmask (`APOSTROPHE`, `KNOWN_PROPER`, `KNOWN_ABBR`, `UNKNOWN_OR_RUNTIME`)
   - **Iterated Dilated 1D Residual Convolutional Network (IDCNN):** stacked residual dilated convolution layers (`k = 3`, default `dilations = [1, 2, 4, 1, 2, 4]`, receptive field 29 tokens) accelerated with register-blocked FMA in `QuantizedMatrix`.
   - **Exact Linear-Chain BIOES/BIO CRF (`BioesViterbiCrf`):** guarantees structurally valid entity spans and outputs softmax-calibrated confidence scores.
   - **Compact `FP32` / `INT8` `.bin.gz` format:** per-row INT8 quantization keeps `medium` models around **~5–6 MB** on disk while running fully thread-safe on CPU with zero external runtime dependencies.

2. **Deterministic Structured Entity Layer (`StructuredEntityDetector`):**
   - Detects `DATE`, `TIME`, `MONEY`, `PERCENT`, `URL`, and `EMAIL` directly from Zemberek's tokenizer and Turkish calendar/currency patterns with zero model size overhead.
   - Smart overlap merging preserves multi-word neural semantic entities (for example, `29 Mayıs Üniversitesi` remains `ORG`, while standalone `29 Mayıs 1453` is tagged `DATE`).

### Entity Types

| Layer | Supported Types |
|-------|-----------------|
| **Neural (`IdcnnCrfNerModel`)** | Model-defined tagset — e.g. 7-type (`PER`, `ORG`, `LOC`, `EVENT`, `PRODUCT`, `WORK_OF_ART`, `MISC`) or classic 3-type (`PER`, `ORG`, `LOC`) |
| **Structured (`StructuredEntityDetector`)** | `DATE`, `TIME`, `MONEY`, `PERCENT`, `URL`, `EMAIL` |

---

## Usage

### Neural + Structured NER

```java
TurkishMorphology morphology = TurkishMorphology.createWithDefaults();
TurkishNer ner = TurkishNer.fromModelFile(
    morphology, Paths.get("ner_tr_medium_int8.bin.gz"));

EntityRecognitionResult result = ner.recognize(
    "Prof. Dr. Cahit Arf, 15 Ekim 1962'de ODTÜ'de 500 TL burs duyurdu.");

for (EntitySpan entity : result.entities()) {
  System.out.println(entity);
}
```

### Multi-sentence Documents & Options

```java
// Split and recognize every sentence in a paragraph/document
List<EntityRecognitionResult> sentences = ner.recognizeParagraph(paragraph);

// Disable structured entities (e.g. for pure neural CoNLL evaluation)
TurkishNer neuralOnly = ner.withStructuredEntities(false);

// Structured entities only (DATE, TIME, MONEY, PERCENT, URL, EMAIL) without loading a neural model
TurkishNer structured = TurkishNer.structuredOnly(morphology);

// Interoperability with legacy NerSentence / NamedEntity consumers
NerSentence legacy = ner.findNamedEntities(sentence);
```

---

## Training & Distilling a `ZNER` Model (PyTorch / Google Colab)

A complete reproducible training, teacher-student distillation (BERTurk / XLM-R or 7-type GLiNER), and Java parity verification pipeline is located in `experiment/scripts/ner/`:

- **Turnkey Colab / Kaggle Notebook:** [`experiment/scripts/ner/Zemberek_Turkish_NER_Colab.ipynb`](../experiment/scripts/ner/Zemberek_Turkish_NER_Colab.ipynb)
- **Feature Aligner (Java):** [`ZemberekNerAligner.java`](../experiment/src/main/java/zemberek/ner/ZemberekNerAligner.java) — aligns CoNLL/BIO, legacy ENAMEX/BRACKET/OPEN_NLP, or raw Turkish text to feature-aligned JSONL.
- **Model & Binary Exporter (Python):** [`model_zner.py`](../experiment/scripts/ner/model_zner.py) — `compact`, `medium` (recommended), and `large` presets.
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
