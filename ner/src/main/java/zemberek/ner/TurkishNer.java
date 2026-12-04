package zemberek.ner;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import zemberek.morphology.TurkishMorphology;
import zemberek.tokenization.Token;
import zemberek.tokenization.TurkishSentenceExtractor;
import zemberek.tokenization.TurkishTokenizer;

/**
 * High-level Turkish Named Entity Recognizer combining Zemberek's morphological analyzer, a
 * pure-Java neural IDCNN-CRF model ({@link IdcnnCrfNerModel}), and a deterministic structured
 * entity layer ({@link StructuredEntityDetector}).
 *
 * <p>Typical usage:
 * <pre>{@code
 * TurkishMorphology morphology = TurkishMorphology.createWithDefaults();
 * TurkishNer ner = TurkishNer.createWithDefaults(morphology);
 *
 * EntityRecognitionResult result = ner.recognize(
 *     "Prof. Dr. Cahit Arf, 15 Ekim 1962'de ODTÜ'de 500 TL burs duyurdu.");
 * for (EntitySpan entity : result.entities()) {
 *   System.out.println(entity);
 * }
 * }</pre>
 */
public final class TurkishNer {

  /** Default classpath resource path for the bundled neural Turkish NER model (4.55 MB INT8). */
  public static final String DEFAULT_MODEL_RESOURCE = "/ner/tr/ner_tr_medium_int8.bin";

  private final TurkishMorphology morphology;
  private final NerFeatureExtractor featureExtractor;
  private final IdcnnCrfNerModel model; // nullable only for structuredOnly()
  private final StructuredEntityDetector structuredDetector;
  private final boolean structuredEnabled;

  public TurkishNer(
      TurkishMorphology morphology,
      IdcnnCrfNerModel model,
      StructuredEntityDetector structuredDetector,
      boolean structuredEnabled) {
    this.morphology = Objects.requireNonNull(morphology, "morphology");
    this.featureExtractor = new NerFeatureExtractor(morphology, TurkishTokenizer.DEFAULT);
    this.model = model;
    this.structuredDetector =
        structuredDetector == null ? new StructuredEntityDetector() : structuredDetector;
    this.structuredEnabled = structuredEnabled;
  }

  /**
   * Creates a recognizer backed by the bundled default Turkish IDCNN-CRF model
   * ({@link #DEFAULT_MODEL_RESOURCE}, 4.55 MB INT8 distilled from Milliyet BERTurk + structured
   * entities).
   */
  public static TurkishNer createWithDefaults(TurkishMorphology morphology) throws IOException {
    return fromResource(morphology, DEFAULT_MODEL_RESOURCE);
  }

  /** Loads a {@code ZNER} model ({@code .bin} or {@code .bin.gz}) from the local filesystem. */
  public static TurkishNer fromModelFile(TurkishMorphology morphology, Path modelFile)
      throws IOException {
    return new TurkishNer(
        morphology, IdcnnCrfNerModel.load(modelFile), new StructuredEntityDetector(), true);
  }

  /** Loads a {@code ZNER} model from a classpath resource. */
  public static TurkishNer fromResource(TurkishMorphology morphology, String resourcePath)
      throws IOException {
    InputStream is = TurkishNer.class.getResourceAsStream(resourcePath);
    if (is == null) {
      throw new IOException(
          "NER model resource not found on classpath: "
              + resourcePath
              + ". Train or supply a model via TurkishNer.fromModelFile(morphology, path).");
    }
    try (InputStream closeable = is) {
      return new TurkishNer(
          morphology, IdcnnCrfNerModel.load(closeable), new StructuredEntityDetector(), true);
    }
  }

  /**
   * Creates a lightweight recognizer that detects only structured entities ({@code URL},
   * {@code EMAIL}, {@code DATE}, {@code TIME}, {@code MONEY}, {@code PERCENT}) without loading a
   * neural model.
   */
  public static TurkishNer structuredOnly(TurkishMorphology morphology) {
    return new TurkishNer(morphology, null, new StructuredEntityDetector(), true);
  }

  /**
   * Returns a copy of this recognizer with structured entity detection enabled or disabled.
   * Disable structured entities when evaluating pure neural model accuracy on CoNLL-style
   * benchmarks.
   */
  public TurkishNer withStructuredEntities(boolean enabled) {
    return new TurkishNer(morphology, model, structuredDetector, enabled);
  }

  public IdcnnCrfNerModel getModel() {
    return model;
  }

  public NerFeatureExtractor getFeatureExtractor() {
    return featureExtractor;
  }

  /** Recognizes entities in a single Turkish sentence. */
  public EntityRecognitionResult recognize(String sentence) {
    if (sentence == null || sentence.isBlank()) {
      return new EntityRecognitionResult(sentence == null ? "" : sentence, List.of(), List.of());
    }
    List<NerFeatureExtractor.NerTokenFeatures> features = featureExtractor.extract(sentence);
    return recognizeFeatures(sentence, features);
  }

  /**
   * Recognizes entities over a pre-tokenized sentence (preserving exact 1-to-1 token alignment for
   * CoNLL / BIO benchmarks).
   */
  public EntityRecognitionResult recognizeFromTokens(List<String> words) {
    if (words == null || words.isEmpty()) {
      return new EntityRecognitionResult("", List.of(), List.of());
    }
    String joined = String.join(" ", words);
    List<NerFeatureExtractor.NerTokenFeatures> features = featureExtractor.extractFromTokens(words);
    return recognizeFeatures(joined, features);
  }

  /**
   * Splits a multi-sentence paragraph or document via {@link TurkishSentenceExtractor#DEFAULT} and
   * recognizes entities in each sentence.
   */
  public List<EntityRecognitionResult> recognizeParagraph(String text) {
    if (text == null || text.isBlank()) {
      return List.of();
    }
    List<String> sentences = TurkishSentenceExtractor.DEFAULT.fromDocument(text);
    List<EntityRecognitionResult> results = new ArrayList<>(sentences.size());
    for (String sentence : sentences) {
      if (!sentence.isBlank()) {
        results.add(recognize(sentence));
      }
    }
    return results;
  }

  /**
   * Convenience interoperability method matching {@link PerceptronNer#findNamedEntities(String)}.
   */
  public NerSentence findNamedEntities(String sentence) {
    return recognize(sentence).toNerSentence();
  }

  /**
   * Convenience interoperability method matching
   * {@link PerceptronNer#findNamedEntities(String, List)}.
   */
  public NerSentence findNamedEntities(String sentence, List<String> words) {
    if (words == null || words.isEmpty()) {
      return new NerSentence(sentence == null ? "" : sentence, List.of());
    }
    List<NerFeatureExtractor.NerTokenFeatures> features = featureExtractor.extractFromTokens(words);
    return recognizeFeatures(sentence == null ? String.join(" ", words) : sentence, features)
        .toNerSentence();
  }

  private EntityRecognitionResult recognizeFeatures(
      String sentenceText, List<NerFeatureExtractor.NerTokenFeatures> features) {
    if (features.isEmpty()) {
      return new EntityRecognitionResult(sentenceText, List.of(), List.of());
    }
    List<Token> tokens = new ArrayList<>(features.size());
    for (NerFeatureExtractor.NerTokenFeatures f : features) {
      tokens.add(f.token());
    }
    List<EntitySpan> neural =
        model == null ? List.of() : model.recognize(sentenceText, tokens, features);
    List<EntitySpan> structured =
        structuredEnabled ? structuredDetector.detect(sentenceText, tokens) : List.of();
    List<EntitySpan> merged = StructuredEntityDetector.mergeEntities(neural, structured);
    return new EntityRecognitionResult(sentenceText, tokens, merged);
  }
}
