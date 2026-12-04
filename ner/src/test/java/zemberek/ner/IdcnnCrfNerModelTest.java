package zemberek.ner;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.BeforeClass;
import org.junit.Test;
import zemberek.core.math.QuantizedMatrix;
import zemberek.morphology.TurkishMorphology;
import zemberek.tokenization.Token;

public class IdcnnCrfNerModelTest {

  private static TurkishMorphology morphology;

  @BeforeClass
  public static void setupMorphology() {
    morphology = TurkishMorphology.createWithDefaults();
  }

  @Test
  public void featureExtractorCapturesTurkishShapesHintsAndCases() {
    NerFeatureExtractor extractor = new NerFeatureExtractor(morphology);
    List<NerFeatureExtractor.NerTokenFeatures> feats =
        extractor.extract("Ahmet TBMM'de Ankara'dan iPhone aldı.");

    assertEquals(6, feats.size());

    // Ahmet
    NerFeatureExtractor.NerTokenFeatures ahmet = feats.get(0);
    assertEquals(NerFeatureExtractor.SHAPE_TITLE, ahmet.shapeId());
    assertTrue((ahmet.lexHintId() & NerFeatureExtractor.HINT_KNOWN_PROPER) != 0);
    assertEquals("Nom", ahmet.caseTag());

    // TBMM'de
    NerFeatureExtractor.NerTokenFeatures tbmm = feats.get(1);
    assertEquals(NerFeatureExtractor.SHAPE_ALL_CAPS_APOS, tbmm.shapeId());
    assertTrue((tbmm.lexHintId() & NerFeatureExtractor.HINT_APOSTROPHE) != 0);
    assertEquals("Loc", tbmm.caseTag());

    // Ankara'dan
    NerFeatureExtractor.NerTokenFeatures ankara = feats.get(2);
    assertEquals(NerFeatureExtractor.SHAPE_TITLE_APOS, ankara.shapeId());
    assertTrue((ankara.lexHintId() & NerFeatureExtractor.HINT_KNOWN_PROPER) != 0);
    assertEquals("Abl", ankara.caseTag());

    // iPhone
    NerFeatureExtractor.NerTokenFeatures iphone = feats.get(3);
    assertEquals(NerFeatureExtractor.SHAPE_MIXED_CASE, iphone.shapeId());

    // "."
    assertEquals(NerFeatureExtractor.SHAPE_PUNCT, feats.get(5).shapeId());
  }

  @Test
  public void fp32AndInt8RoundTripParityAndThreadSafety() throws Exception {
    IdcnnCrfNerModel fp32 = buildSyntheticModel(false, 123L);
    IdcnnCrfNerModel int8 = buildSyntheticModel(true, 123L);

    Path fp32Path = Files.createTempFile("zner_fp32_", ".bin");
    Path int8GzPath = Files.createTempFile("zner_int8_", ".bin.gz");
    try {
      fp32.save(fp32Path);
      int8.save(int8GzPath);
      assertTrue(Files.size(int8GzPath) < Files.size(fp32Path));

      IdcnnCrfNerModel loadedFp32 = IdcnnCrfNerModel.load(fp32Path);
      IdcnnCrfNerModel loadedInt8 = IdcnnCrfNerModel.load(int8GzPath);

      NerFeatureExtractor extractor = new NerFeatureExtractor(morphology);
      String sentence = "Prof. Dr. Cahit Arf 15 Ekim 1962'de ODTÜ'de 500 TL ödül kazandı.";
      List<NerFeatureExtractor.NerTokenFeatures> feats = extractor.extract(sentence);

      float[] eOrig = fp32.scoreEmissions(feats);
      float[] eLoadedFp32 = loadedFp32.scoreEmissions(feats);
      float[] eLoadedInt8 = loadedInt8.scoreEmissions(feats);

      assertEquals(eOrig.length, eLoadedFp32.length);
      for (int i = 0; i < eOrig.length; i++) {
        assertEquals("FP32 round-trip exact match", eOrig[i], eLoadedFp32[i], 1e-5f);
        assertEquals("FP32 vs INT8 parity", eOrig[i], eLoadedInt8[i], 0.15f);
      }

      // Concurrent thread safety check
      List<String> expectedTags = loadedInt8.predictTags(feats);
      ExecutorService pool = Executors.newFixedThreadPool(4);
      try {
        List<Callable<List<String>>> tasks = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
          tasks.add(() -> loadedInt8.predictTags(feats));
        }
        for (Future<List<String>> fut : pool.invokeAll(tasks)) {
          assertEquals(expectedTags, fut.get());
        }
      } finally {
        pool.shutdown();
      }

      // End-to-end TurkishNer facade check
      TurkishNer ner = new TurkishNer(morphology, loadedInt8, new StructuredEntityDetector(), true);
      EntityRecognitionResult result = ner.recognize(sentence);
      assertNotNull(result);
      assertEquals(feats.size(), result.tokens().size());
      assertFalse(result.entities().isEmpty());

      NerSentence legacy = ner.findNamedEntities(sentence);
      assertEquals(feats.size(), legacy.tokens.size());

      List<EntityRecognitionResult> para =
          ner.recognizeParagraph("Ahmet Ankara'ya gitti. 250 TL harcadı.");
      assertEquals(2, para.size());

      // Structured-only mode without neural model
      TurkishNer structuredOnly = TurkishNer.structuredOnly(morphology);
      EntityRecognitionResult sRes = structuredOnly.recognize("Fiyat 250 TL ve %20 indirim.");
      assertEquals(2, sRes.entities().size());
      assertEquals(1, sRes.entitiesOfType("MONEY").size());
      assertEquals(1, sRes.entitiesOfType("PERCENT").size());

      // Pre-tokenized input & NerSentence normalization parity
      EntityRecognitionResult tokRes =
          ner.withStructuredEntities(false).recognizeFromTokens(List.of("Ahmet", "500", "."));
      assertEquals(3, tokRes.tokens().size());
      assertTrue(tokRes.structuredEntities().isEmpty());
      NerSentence legacyTok = tokRes.toNerSentence();
      assertEquals(NerDataSet.normalizeForNer("Ahmet"), legacyTok.tokens.get(0).getNormalized());
      assertEquals(NerDataSet.normalizeForNer("500"), legacyTok.tokens.get(1).getNormalized());

      NerSentence overloadRes = ner.findNamedEntities("Ahmet Ankara'da .", List.of("Ahmet", "Ankara'da", "."));
      assertEquals(3, overloadRes.tokens.size());
      assertEquals(NerDataSet.normalizeForNer("Ankara'da"), overloadRes.tokens.get(1).getNormalized());

      // Emoji / supplementary Unicode round-trip (must not throw UTFDataFormatException)
      List<NerFeatureExtractor.NerTokenFeatures> emojiFeats =
          extractor.extract("Ahmet 😀 Ankara'da!");
      assertEquals(emojiFeats.size(), loadedInt8.predictTags(emojiFeats).size());
    } finally {
      Files.deleteIfExists(fp32Path);
      Files.deleteIfExists(int8GzPath);
    }
  }

  private static IdcnnCrfNerModel buildSyntheticModel(boolean quantizeInt8, long seed) {
    Random rng = new Random(seed);
    int[] dilations = {1, 2, 4};
    IdcnnCrfNerModel.Config cfg = new IdcnnCrfNerModel.Config(
        16, // lemmaDim
        16, // wordDim
        8,  // charDim
        8,  // charFilters (x3 kernels = 24)
        16, // maxCharLen
        4,  // shapeDim
        4,  // posDim
        4,  // secPosDim
        4,  // caseDim
        4,  // lexHintDim
        32, // hiddenDim
        dilations);

    String[] lemmaVocab = {"<PAD>", "<UNK>", "ahmet", "ankara", "odtü", "cahit", "arf", "😀"};
    String[] wordVocab = {"<PAD>", "<UNK>", "ahmet", "ankara'da", "odtü'de", "500", "tl", "😀"};
    String[] charVocab = {
        "<PAD>", "<UNK>", "A", "a", "h", "m", "e", "t", "O", "D", "T", "Ü", "'", "d", "k", "r", "ı", "’", "₺"
    };
    String[] posVocab = {"<UNK>", "Noun", "Verb", "Adj", "Num", "Punc"};
    String[] secPosVocab = {"<UNK>", "None", "Prop", "Abbrv", "Card"};
    String[] caseVocab = {"<UNK>", "None", "Nom", "Dat", "Loc", "Abl", "Gen", "Acc", "Ins"};
    String[] tagVocab = {
        "O",
        "B-PER", "I-PER", "E-PER", "S-PER",
        "B-ORG", "I-ORG", "E-ORG", "S-ORG",
        "B-LOC", "I-LOC", "E-LOC", "S-LOC"
    };

    QuantizedMatrix lemmaEmb = makeMatrix(rng, lemmaVocab.length, cfg.lemmaDim(), quantizeInt8);
    QuantizedMatrix wordEmb = makeMatrix(rng, wordVocab.length, cfg.wordDim(), quantizeInt8);
    QuantizedMatrix charEmb = makeMatrix(rng, charVocab.length, cfg.charDim(), quantizeInt8);
    QuantizedMatrix shapeEmb = makeMatrix(rng, NerFeatureExtractor.NUM_SHAPES, cfg.shapeDim(), false);
    QuantizedMatrix posEmb = makeMatrix(rng, posVocab.length, cfg.posDim(), false);
    QuantizedMatrix secPosEmb = makeMatrix(rng, secPosVocab.length, cfg.secPosDim(), false);
    QuantizedMatrix caseEmb = makeMatrix(rng, caseVocab.length, cfg.caseDim(), false);
    QuantizedMatrix lexEmb =
        makeMatrix(rng, NerFeatureExtractor.NUM_LEX_HINTS, cfg.lexHintDim(), false);

    QuantizedMatrix[] charConvW = new QuantizedMatrix[3];
    float[][] charConvB = new float[3][];
    int[] kernels = {2, 3, 4};
    for (int i = 0; i < 3; i++) {
      charConvW[i] = makeMatrix(rng, cfg.charFilters(), kernels[i] * cfg.charDim(), quantizeInt8);
      charConvB[i] = makeVec(rng, cfg.charFilters(), 0.1f);
    }

    QuantizedMatrix inProjW = makeMatrix(rng, cfg.hiddenDim(), cfg.inputDim(), quantizeInt8);
    float[] inProjB = makeVec(rng, cfg.hiddenDim(), 0.1f);
    float[] inLnGamma = ones(cfg.hiddenDim());
    float[] inLnBeta = new float[cfg.hiddenDim()];

    IdcnnCrfNerModel.DilatedConvLayer[] layers =
        new IdcnnCrfNerModel.DilatedConvLayer[dilations.length];
    for (int i = 0; i < dilations.length; i++) {
      layers[i] = new IdcnnCrfNerModel.DilatedConvLayer(
          dilations[i],
          makeMatrix(rng, cfg.hiddenDim(), cfg.hiddenDim(), quantizeInt8),
          makeMatrix(rng, cfg.hiddenDim(), cfg.hiddenDim(), quantizeInt8),
          makeMatrix(rng, cfg.hiddenDim(), cfg.hiddenDim(), quantizeInt8),
          makeVec(rng, cfg.hiddenDim(), 0.1f),
          ones(cfg.hiddenDim()),
          new float[cfg.hiddenDim()]);
    }

    QuantizedMatrix emitW = makeMatrix(rng, tagVocab.length, cfg.hiddenDim(), quantizeInt8);
    float[] emitB = makeVec(rng, tagVocab.length, 0.1f);
    BioesViterbiCrf crf = new BioesViterbiCrf(
        tagVocab,
        makeVec(rng, tagVocab.length * tagVocab.length, 0.2f),
        makeVec(rng, tagVocab.length, 0.2f),
        makeVec(rng, tagVocab.length, 0.2f));

    return new IdcnnCrfNerModel(
        cfg,
        lemmaVocab,
        wordVocab,
        charVocab,
        posVocab,
        secPosVocab,
        caseVocab,
        lemmaEmb,
        wordEmb,
        charEmb,
        shapeEmb,
        posEmb,
        secPosEmb,
        caseEmb,
        lexEmb,
        charConvW,
        charConvB,
        inProjW,
        inProjB,
        inLnGamma,
        inLnBeta,
        layers,
        emitW,
        emitB,
        crf);
  }

  private static QuantizedMatrix makeMatrix(Random rng, int rows, int cols, boolean int8) {
    float[] data = new float[rows * cols];
    float scale = (float) (0.3 / Math.sqrt(Math.max(1, cols)));
    for (int i = 0; i < data.length; i++) {
      data[i] = (float) (rng.nextGaussian() * scale);
    }
    return int8
        ? QuantizedMatrix.quantizePerRowInt8(rows, cols, data)
        : QuantizedMatrix.ofFloat(rows, cols, data);
  }

  private static float[] makeVec(Random rng, int len, float scale) {
    float[] v = new float[len];
    for (int i = 0; i < len; i++) {
      v[i] = (float) (rng.nextGaussian() * scale);
    }
    return v;
  }

  private static float[] ones(int len) {
    float[] v = new float[len];
    for (int i = 0; i < len; i++) {
      v[i] = 1.0f;
    }
    return v;
  }
}
