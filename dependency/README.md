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

## How It Works

1. **Morphological Disambiguation & UD v2 MWT Projection**
   Turkish is an agglutinative language where a single orthographic word frequently corresponds to multiple Universal Dependencies syntactic words (e.g., bound copular enclitics like `başlıyorlarmış -> başlıyorlar + mış` or derivational `-ki` like `Evdeki -> Evde + ki`). Before neural scoring, Zemberek disambiguates the sentence with `TurkishMorphology` and projects each word via `ConlluFormatter.projectSentence` into UD v2 Multi-Word Token (MWT) spans and syntactic tokens annotated with `LEMMA`, `UPOS`, `XPOS`, and morphological `FEATS` (case, possessive, tense/aspect/modality, polarity, voice, etc.).

2. **Morphology-Aware Token Representation**
   Rather than relying on a huge surface-form vocabulary that fragments across Turkish inflections, each syntactic token (plus a synthetic `<ROOT>` node at position `0`) combines five compact embeddings (bundled `medium` preset, ~4.48M parameters):
   - **Lemma embedding (`96d`):** Turkish-locale lowercased lemmas (`21,375` entries).
   - **Character CNN (`96d`):** `24d` character embeddings passed through parallel 1D convolutions of kernel widths `2, 3, 4` (`32` filters each) with ReLU and max-pooling over valid character windows to capture suffix structure, capitalization, numbers, and out-of-vocabulary words.
   - **UD tag & feature embeddings:** `UPOS` (`24d`), `XPOS` (`24d`), and a mean-pooled bag of `Key=Value` morphological `FEATS` (`48d`, `72` features).
   - The concatenated `288d` vector is projected through `Linear(288 -> 256) + LayerNorm + ReLU`.

3. **Contextual Sequence Encoding (2-Layer BiGRU)**
   A 2-layer bidirectional GRU (`hidden = 224` per direction, `448d` output) encodes left-to-right and right-to-left syntactic context across the sentence.

4. **Deep Biaffine Arc & Relation Scoring**
   Following Dozat & Manning (2017), four dedicated single-layer MLPs with `LeakyReLU(0.1)` project each contextual token state $h_i$ into specialized dependent and head representations for arcs (`224d`) and relation labels (`96d`). Every directed candidate edge $(j \to i)$ is scored with a biaffine transformation (including bias augmentation):
   $$s_{\text{arc}}(i, j) = [r^{\text{arc-dep}}_i;\, 1]^\top \, U_{\text{arc}} \, [r^{\text{arc-head}}_j;\, 1]$$
   Once the winning head $h(i)$ of each token $i$ is decoded, a label-specific biaffine tensor $U_{\text{rel}}$ scores all `47` UD dependency relations on $(i, h(i))$ directly—avoiding full $O(N^2 \cdot |L|)$ label tensor computation at inference time.

5. **Exact Non-Projective Single-Root MST Decoding**
   Turkish allows flexible constituent ordering (scrambling, extraposition, topicalization) that produces non-projective dependency trees. Instead of greedy argmax (which can produce cycles or multiple roots) or projective dynamic programming, `ChuLiuEdmonds.decodeSingleRoot` computes the exact maximum spanning arborescence over the `(N+1) x (N+1)` arc score matrix using the Chu–Liu/Edmonds algorithm with a single-root constraint ensuring exactly one token attaches to `<ROOT>`.

6. **Teacher–Student Knowledge Distillation (`BERTurk -> BiGRU`)**
   To approach Transformer accuracy inside a `4.21 MB` CPU model, the bundled model is trained in three stages:
   - **Feature Alignment:** Gold `UD_Turkish-BOUN` sentences are aligned with Zemberek's exact morphological output (`UdConlluAligner`) so training and runtime features match.
   - **Transformer Teacher:** A Deep Biaffine teacher backed by `BERTurk` (`dbmdz/bert-base-turkish-cased`, `445 MB`) is fine-tuned on the aligned `UD_Turkish-BOUN` train split (`82.96%` test UAS / `75.65%` LAS).
   - **Confidence-Filtered Silver Distillation:** The teacher parses ~109k diverse unlabeled Turkish sentences (Turkish Wikipedia, Turkish C4 web/news/essays, and raw texts from public Turkish UD treebanks), retaining `78,138` high-confidence trees (`min_conf = 0.85`). The compact `medium` BiGRU student is trained jointly on `3x` oversampled gold `UD_Turkish-BOUN` + `0.6x`-weighted silver trees, gaining `+4.36` UAS / `+5.42` LAS over supervised-only training.

7. **Per-Row INT8 Quantization & Pure-Java FMA Runtime (`ZDEP` v1)**
   - Weights are stored in a custom gzipped binary format (`ZDEP` v1) with symmetric per-row INT8 quantization ($\text{scale}_r = \max_c |W_{r,c}| / 127$), shrinking the model from `15.95 MB` (FP32) to `4.21 MB` (INT8) while preserving `99.56%` UAS / `99.48%` LAS / `100.00%` Root parity against PyTorch FP32.
   - On load (`~107 ms`), compute matrices unpack once to row-major `float[]` (while embedding tables stay compact in INT8) so JVM C2 auto-vectorizes 4-way unrolled `Math.fma` dot products (`~695 tok/s` single-threaded CPU). All model weights are immutable and per-sentence scratch buffers are pooled via `ThreadLocal` for thread-safe, low-GC inference.

## Benchmark (`UD_Turkish-BOUN` Test, 979 sents / 12,210 tokens)

| Model | Disk Size | Runtime | Test UAS | Test LAS | Root Acc | Exact Sent |
| :--- | :---: | :--- | :---: | :---: | :---: | :---: |
| Supervised Baseline (`medium`) | `2.70 MB` | Pure Java (0 deps) | `76.18%` | `67.84%` | `84.68%` | `18.28%` |
| **Bundled Default (`dep_boun_medium_int8`)** | **`4.21 MB`** | **Pure Java (0 deps)** | **`80.54%`** | **`73.26%`** | **`87.84%`** | **`23.39%`** |
| BERTurk Teacher (reference) | `445 MB` | PyTorch GPU | `82.96%` | `75.65%` | — | — |

### Runtime Speed & Latency (Single-Threaded CPU, Java 21)

Measured on real `UD_Turkish-BOUN` prose (`979` sentences, `~12.5` UD tokens/sentence average) using the bundled `dep_boun_medium_int8.bin.gz` model (`~85–110 ms` one-time load):

| Stage / Environment | Sentences / sec | Tokens / sec | Avg Latency / Sentence |
| :--- | :---: | :---: | :---: |
| Morphology + Disambiguation + UD Projection (`Xeon @ 2.30 GHz`) | `~5,390 sent/s` | `~68,140 tok/s` | `0.19 ms` |
| **End-to-End Dependency Parse** (`parser.parse(text)`, `Xeon @ 2.30 GHz`) | **`~45 sent/s`** | **`~570 tok/s`** | **`22.0 ms`** |
| **Neural Parser Throughput** (`Colab Xeon CPU`, `UD_Turkish-BOUN` test) | **`~56 sent/s`** | **`~695 tok/s`** | **`18.0 ms`** |

> **Notes:** Morphological analysis and CoNLL-U projection account for `< 1%` of end-to-end runtime; nearly all time is spent in the 2-layer BiGRU and biaffine matrix multiplications. Because model weights are immutable and scratch buffers are `ThreadLocal`, throughput scales linearly across threads when parsing sentences concurrently, and modern desktop/Apple Silicon CPUs typically run 2–3× faster per thread than a 2.30 GHz cloud Xeon.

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

## References & Resources

### Parsing Architecture & Algorithms
- **Deep Biaffine Attention:** Timothy Dozat and Christopher D. Manning. 2017. *Deep Biaffine Attention for Neural Dependency Parsing*. In *Proceedings of ICLR 2017*. https://arxiv.org/abs/1611.01734
- **Non-Projective MST Dependency Parsing:** Ryan McDonald, Fernando Pereira, Kiril Ribarov, and Jan Hajič. 2005. *Non-projective Dependency Parsing using Spanning Tree Algorithms*. In *Proceedings of HLT/EMNLP 2005*, pp. 523–530. https://aclanthology.org/H05-1066/
- **Chu–Liu/Edmonds Arborescence Algorithm:**
  - Yoeng-Jin Chu and Tseng-Hong Liu. 1965. *On the Shortest Arborescence of a Directed Graph*. *Science Sinica*, 14:1396–1400.
  - Jack Edmonds. 1967. *Optimum Branchings*. *Journal of Research of the National Bureau of Standards*, 71B(4):233–240.
- **Gated Recurrent Units (GRU):** Kyunghyun Cho, Bart van Merriënboer, Caglar Gulcehre, Dzmitry Bahdanau, Fethi Bougares, Holger Schwenk, and Yoshua Bengio. 2014. *Learning Phrase Representations using RNN Encoder–Decoder for Statistical Machine Translation*. In *Proceedings of EMNLP 2014*. https://aclanthology.org/D14-1179/
- **Character-Level CNN Representations:** Xuezhe Ma and Eduard Hovy. 2016. *End-to-end Sequence Labeling via Bi-directional LSTM-CNNs-CRF*. In *Proceedings of ACL 2016*. https://aclanthology.org/P16-1101/
- **Knowledge Distillation for Compact Sequence & Parsing Models:**
  - Geoffrey Hinton, Oriol Vinyals, and Jeff Dean. 2015. *Distilling the Knowledge in a Neural Network*. https://arxiv.org/abs/1503.02531
  - Yoon Kim and Alexander M. Rush. 2016. *Sequence-Level Knowledge Distillation*. In *Proceedings of EMNLP 2016*. https://aclanthology.org/D16-1139/
  - Adhiguna Kuncoro, Miguel Ballesteros, Lingpeng Kong, Chris Dyer, and Noah A. Smith. 2016. *Distilling an Ensemble of Greedy Dependency Parsers into One MST Parser*. In *Proceedings of EMNLP 2016*. https://aclanthology.org/D16-1180/

### Turkish Datasets & Pretrained Models
- **Universal Dependencies v2:** Marie-Catherine de Marneffe, Christopher D. Manning, Joakim Nivre, and Daniel Zeman. 2021. *Universal Dependencies*. *Computational Linguistics*, 47(2):255–308. https://universaldependencies.org/
- **UD_Turkish-BOUN Treebank:** Utku Türk, Furkan Atmaca, Şaziye Betül Özateş, Gözde Berk, Seyyit Talha Bedir, Abdullatif Köksal, Balkız Öztürk Başaran, Tunga Güngör, and Arzucan Özgür. 2022. *Resources for Turkish Dependency Parsing: Introducing the BOUN Treebank and the BoAT Annotation Tool*. *Language Resources and Evaluation*, 56:259–307. https://github.com/UniversalDependencies/UD_Turkish-BOUN
- **BERTurk (Distillation Teacher):** Stefan Schweter. 2020. *BERTurk — BERT models for Turkish* (`dbmdz/bert-base-turkish-cased`). Zenodo. https://huggingface.co/dbmdz/bert-base-turkish-cased
- **Unlabeled Turkish Distillation Texts:** Turkish Wikipedia (`wikimedia/wikipedia`), Multilingual C4 (`allenai/c4` / `mc4`), and raw sentence texts from public Turkish Universal Dependencies treebanks (`UD_Turkish-IMST`, `UD_Turkish-Kenet`, `UD_Turkish-Penn`, `UD_Turkish-Atis`, `UD_Turkish-Tourism`, `UD_Turkish-FrameNet`).
