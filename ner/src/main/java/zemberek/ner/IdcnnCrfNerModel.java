package zemberek.ner;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import zemberek.core.collections.IntIntMap;
import zemberek.core.collections.UIntValueMap;
import zemberek.core.math.QuantizedMatrix;
import zemberek.core.math.QuantizedMatrix.TransposedFloatMatrix;
import zemberek.tokenization.Token;

/**
 * Pure-Java neural Named Entity Recognition engine implementing a morphology-aware
 * <b>Iterated Dilated Convolutional Network + Linear-Chain BIOES CRF ({@code ZNER} v1)</b>.
 *
 * <p>Architecture (bit-exact with {@code experiment/scripts/ner/model_zner.py}):
 * <ol>
 *   <li>Token representation: {@code [LemmaEmb ; WordEmb ; CharCNN(original-case, k=2,3,4) ;
 *       ShapeEmb(12) ; PosEmb ; SecPosEmb ; CaseEmb ; LexHintEmb(16)]}.
 *   <li>Input projection: {@code h0 = ReLU(LayerNorm(W_in * x + b_in))}.
 *   <li>Stacked Dilated 1D Residual Conv blocks ({@code k=3}, configurable dilations e.g.
 *       {@code [1, 2, 4, 1, 2, 4]}): {@code h_{l+1} = LayerNorm(h_l + ReLU(Conv1d_d(h_l)))}.
 *   <li>Emission projection ({@code W_emit * h + b_emit}) followed by exact {@link BioesViterbiCrf}
 *       Viterbi decoding.
 * </ol>
 *
 * <p>Thread-safe: all model weights are immutable after construction and inference scratch buffers
 * are managed via {@link ThreadLocal}. Supports both full-precision {@code FP32} and per-row
 * {@code INT8} quantized {@code ZNER} files (plain {@code .bin} or gzip-compressed {@code .bin.gz}).
 */
public final class IdcnnCrfNerModel {

  public static final int MAGIC = 0x5A4E4552; // "ZNER"
  public static final int FORMAT_VERSION = 1;
  private static final float LAYER_NORM_EPS = 1e-5f;
  private static final int[] CHAR_KERNELS = {2, 3, 4};
  private static final int FAST_CHAR_TABLE_SIZE = 1024;
  private static final int MAX_UTF8_STRING_BYTES = 1 << 20; // 1 MB safety bound per vocab token

  /** Immutable model hyperparameters. */
  public record Config(
      int lemmaDim,
      int wordDim,
      int charDim,
      int charFilters,
      int maxCharLen,
      int shapeDim,
      int posDim,
      int secPosDim,
      int caseDim,
      int lexHintDim,
      int hiddenDim,
      int[] dilations) {

    public Config {
      dilations = dilations.clone();
    }

    public int inputDim() {
      return lemmaDim
          + wordDim
          + CHAR_KERNELS.length * charFilters
          + shapeDim
          + posDim
          + secPosDim
          + caseDim
          + lexHintDim;
    }

    public int numLayers() {
      return dilations.length;
    }
  }

  /** One dilated 1D residual convolution layer ({@code k = 3}, dilation {@code d}). */
  public static final class DilatedConvLayer {
    public final int dilation;
    // Retained only when constructed explicitly for serialization; null on load() to save RAM.
    final QuantizedMatrix wLeftStored;
    final QuantizedMatrix wMidStored;
    final QuantizedMatrix wRightStored;

    // Transposed 0-based FP32 compute views for AVX2/NEON SIMD auto-vectorized batched matmul
    final TransposedFloatMatrix wLeftCompute;
    final TransposedFloatMatrix wMidCompute;
    final TransposedFloatMatrix wRightCompute;

    public final float[] bias;    // [hiddenDim]
    public final float[] lnGamma; // [hiddenDim]
    public final float[] lnBeta;  // [hiddenDim]

    public DilatedConvLayer(
        int dilation,
        QuantizedMatrix wLeft,
        QuantizedMatrix wMid,
        QuantizedMatrix wRight,
        float[] bias,
        float[] lnGamma,
        float[] lnBeta) {
      this(dilation, wLeft, wMid, wRight, bias, lnGamma, lnBeta, true);
    }

    DilatedConvLayer(
        int dilation,
        QuantizedMatrix wLeft,
        QuantizedMatrix wMid,
        QuantizedMatrix wRight,
        float[] bias,
        float[] lnGamma,
        float[] lnBeta,
        boolean retainPacked) {
      this.dilation = dilation;
      this.wLeftStored = retainPacked ? wLeft : null;
      this.wMidStored = retainPacked ? wMid : null;
      this.wRightStored = retainPacked ? wRight : null;
      this.wLeftCompute = wLeft.toTransposedFloat();
      this.wMidCompute = wMid.toTransposedFloat();
      this.wRightCompute = wRight.toTransposedFloat();
      this.bias = bias;
      this.lnGamma = lnGamma;
      this.lnBeta = lnBeta;
    }
  }

  final Config config;

  // Vocabularies (open-addressed primitive maps to minimize heap & eliminate boxing)
  final String[] idToLemma;
  final UIntValueMap<String> lemmaToId;
  final String[] idToWord;
  final UIntValueMap<String> wordToId;
  final String[] idToChar;
  final int[] fastCharToId;    // flat table for char < 1024 (ASCII + Latin-1 + Turkish Latin Ext-A)
  final IntIntMap extraCharToId; // fallback for char >= 1024 (e.g. '’', '₺', '€')
  final String[] idToPos;
  final UIntValueMap<String> posToId;
  final String[] idToSecPos;
  final UIntValueMap<String> secPosToId;
  final String[] idToCase;
  final UIntValueMap<String> caseToId;

  // Embedding tables (large tables stay quantized in native storage format for low RAM footprint)
  final QuantizedMatrix lemmaEmb;
  final QuantizedMatrix wordEmb;
  final QuantizedMatrix charEmb;
  final QuantizedMatrix shapeEmb;
  final QuantizedMatrix posEmb;
  final QuantizedMatrix secPosEmb;
  final QuantizedMatrix caseEmb;
  final QuantizedMatrix lexHintEmb;

  // CharCNN k=2,3,4
  final QuantizedMatrix[] charConvWStored; // nullable on load()
  final TransposedFloatMatrix[] charConvWCompute;
  final float[][] charConvB;

  // Input projection + LayerNorm
  final QuantizedMatrix inProjWStored; // nullable on load()
  final TransposedFloatMatrix inProjWCompute;
  final float[] inProjB;
  final float[] inLnGamma;
  final float[] inLnBeta;

  // Stacked dilated residual blocks
  final DilatedConvLayer[] convLayers;

  // Emission head
  final QuantizedMatrix emitWStored; // nullable on load()
  final TransposedFloatMatrix emitWCompute;
  final float[] emitB;

  // CRF Viterbi decoder
  final BioesViterbiCrf crf;

  private final ThreadLocal<Scratch> scratchLocal = ThreadLocal.withInitial(Scratch::new);

  public IdcnnCrfNerModel(
      Config config,
      String[] idToLemma,
      String[] idToWord,
      String[] idToChar,
      String[] idToPos,
      String[] idToSecPos,
      String[] idToCase,
      QuantizedMatrix lemmaEmb,
      QuantizedMatrix wordEmb,
      QuantizedMatrix charEmb,
      QuantizedMatrix shapeEmb,
      QuantizedMatrix posEmb,
      QuantizedMatrix secPosEmb,
      QuantizedMatrix caseEmb,
      QuantizedMatrix lexHintEmb,
      QuantizedMatrix[] charConvW,
      float[][] charConvB,
      QuantizedMatrix inProjW,
      float[] inProjB,
      float[] inLnGamma,
      float[] inLnBeta,
      DilatedConvLayer[] convLayers,
      QuantizedMatrix emitW,
      float[] emitB,
      BioesViterbiCrf crf) {
    this(
        config,
        idToLemma,
        idToWord,
        idToChar,
        idToPos,
        idToSecPos,
        idToCase,
        lemmaEmb,
        wordEmb,
        charEmb,
        shapeEmb,
        posEmb,
        secPosEmb,
        caseEmb,
        lexHintEmb,
        charConvW,
        charConvB,
        inProjW,
        inProjB,
        inLnGamma,
        inLnBeta,
        convLayers,
        emitW,
        emitB,
        crf,
        true);
  }

  private IdcnnCrfNerModel(
      Config config,
      String[] idToLemma,
      String[] idToWord,
      String[] idToChar,
      String[] idToPos,
      String[] idToSecPos,
      String[] idToCase,
      QuantizedMatrix lemmaEmb,
      QuantizedMatrix wordEmb,
      QuantizedMatrix charEmb,
      QuantizedMatrix shapeEmb,
      QuantizedMatrix posEmb,
      QuantizedMatrix secPosEmb,
      QuantizedMatrix caseEmb,
      QuantizedMatrix lexHintEmb,
      QuantizedMatrix[] charConvW,
      float[][] charConvB,
      QuantizedMatrix inProjW,
      float[] inProjB,
      float[] inLnGamma,
      float[] inLnBeta,
      DilatedConvLayer[] convLayers,
      QuantizedMatrix emitW,
      float[] emitB,
      BioesViterbiCrf crf,
      boolean retainPackedCompute) {
    this.config = config;
    this.idToLemma = idToLemma;
    this.lemmaToId = buildIndex(idToLemma);
    this.idToWord = idToWord;
    this.wordToId = buildIndex(idToWord);
    this.idToChar = idToChar;
    this.fastCharToId = new int[FAST_CHAR_TABLE_SIZE];
    Arrays.fill(this.fastCharToId, 1); // 1 = <UNK>
    this.extraCharToId = buildCharIndex(idToChar, this.fastCharToId);
    this.idToPos = idToPos;
    this.posToId = buildIndex(idToPos);
    this.idToSecPos = idToSecPos;
    this.secPosToId = buildIndex(idToSecPos);
    this.idToCase = idToCase;
    this.caseToId = buildIndex(idToCase);

    this.lemmaEmb = lemmaEmb;
    this.wordEmb = wordEmb;
    this.charEmb = charEmb;
    this.shapeEmb = shapeEmb.unpackToFloat();
    this.posEmb = posEmb.unpackToFloat();
    this.secPosEmb = secPosEmb.unpackToFloat();
    this.caseEmb = caseEmb.unpackToFloat();
    this.lexHintEmb = lexHintEmb.unpackToFloat();

    this.charConvWStored = retainPackedCompute ? charConvW : null;
    this.charConvWCompute = new TransposedFloatMatrix[charConvW.length];
    for (int i = 0; i < charConvW.length; i++) {
      this.charConvWCompute[i] = charConvW[i].toTransposedFloat();
    }
    this.charConvB = charConvB;

    this.inProjWStored = retainPackedCompute ? inProjW : null;
    this.inProjWCompute = inProjW.toTransposedFloat();
    this.inProjB = inProjB;
    this.inLnGamma = inLnGamma;
    this.inLnBeta = inLnBeta;

    this.convLayers = convLayers;

    this.emitWStored = retainPackedCompute ? emitW : null;
    this.emitWCompute = emitW.toTransposedFloat();
    this.emitB = emitB;
    this.crf = crf;
  }

  public Config getConfig() {
    return config;
  }

  public BioesViterbiCrf getCrf() {
    return crf;
  }

  public String[] getTagVocab() {
    return crf.getIdToTag();
  }

  /**
   * Recognizes named entities in a sentence whose features were extracted by
   * {@link NerFeatureExtractor}.
   */
  public List<EntitySpan> recognize(
      String sentenceText, List<NerFeatureExtractor.NerTokenFeatures> features) {
    int n = features.size();
    if (n == 0) {
      return List.of();
    }
    List<Token> tokens = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      tokens.add(features.get(i).token());
    }
    return recognize(sentenceText, tokens, features);
  }

  /** Package-private overload reusing an already-extracted {@code tokens} list. */
  List<EntitySpan> recognize(
      String sentenceText,
      List<Token> tokens,
      List<NerFeatureExtractor.NerTokenFeatures> features) {
    int n = features.size();
    if (n == 0) {
      return List.of();
    }
    Scratch s = scratchLocal.get();
    s.ensure(n, config, crf.numTags());

    computeEmissionsInto(features, s);
    crf.decode(s.emissions, n, s.decodedTags, s.dpPrev, s.dpCurr, s.backptr);
    return crf.extractSpans(sentenceText, tokens, s.decodedTags, s.emissions);
  }

  /**
   * Computes raw CRF emission scores {@code [seqLen * numTags]} for testing and Python/Java parity
   * verification.
   */
  public float[] scoreEmissions(List<NerFeatureExtractor.NerTokenFeatures> features) {
    int n = features.size();
    int k = crf.numTags();
    if (n == 0) {
      return new float[0];
    }
    Scratch s = scratchLocal.get();
    s.ensure(n, config, k);
    computeEmissionsInto(features, s);
    return Arrays.copyOf(s.emissions, n * k);
  }

  /** Decodes raw BIOES/BIO tag names for each token. */
  public List<String> predictTags(List<NerFeatureExtractor.NerTokenFeatures> features) {
    int n = features.size();
    if (n == 0) {
      return List.of();
    }
    Scratch s = scratchLocal.get();
    s.ensure(n, config, crf.numTags());
    computeEmissionsInto(features, s);
    crf.decode(s.emissions, n, s.decodedTags, s.dpPrev, s.dpCurr, s.backptr);
    List<String> tags = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      tags.add(crf.tagName(s.decodedTags[i]));
    }
    return tags;
  }

  private void computeEmissionsInto(
      List<NerFeatureExtractor.NerTokenFeatures> features, Scratch s) {
    int n = features.size();
    int inputDim = config.inputDim();
    int hiddenDim = config.hiddenDim();

    // 1. Assemble contiguous token input features [n, inputDim] and run batched input projection
    float[] tokenFeats = s.tokenFeats;
    for (int t = 0; t < n; t++) {
      buildTokenInput(features.get(t), tokenFeats, t * inputDim, s);
    }
    float[] hA = s.hA;
    float[] hB = s.hB;
    inProjWCompute.matMulAddBiasBatch(
        tokenFeats, 0, inProjB, hA, 0, n, s.b0, s.b1, s.b2, s.b3);
    for (int t = 0; t < n; t++) {
      layerNormReluInPlace(hA, t * hiddenDim, hiddenDim, inLnGamma, inLnBeta);
    }

    // 2. Stacked dilated 1D residual convolution layers using SIMD saxpy4 kernels
    for (DilatedConvLayer layer : convLayers) {
      int d = layer.dilation;
      // Center kernel initializes hB with bias + W_mid * hA[t]
      layer.wMidCompute.matMulAddBiasBatch(
          hA, 0, layer.bias, hB, 0, n, s.b0, s.b1, s.b2, s.b3);
      // Left and right dilated taps:
      // hB[t] += W_left * hA[t - d]  for t in [d, n)
      // hB[t] += W_right * hA[t + d] for t in [0, n - d)
      if (n > d) {
        int count = n - d;
        layer.wLeftCompute.matMulAccumulateBatch(
            hA, 0, hB, d, count, s.b0, s.b1, s.b2, s.b3);
        layer.wRightCompute.matMulAccumulateBatch(
            hA, d, hB, 0, count, s.b0, s.b1, s.b2, s.b3);
      }
      // Residual + ReLU + LayerNorm: h_next[t] = LayerNorm(hA[t] + ReLU(hB[t]))
      for (int t = 0; t < n; t++) {
        int off = t * hiddenDim;
        for (int c = 0; c < hiddenDim; c++) {
          float convOut = hB[off + c];
          hB[off + c] = hA[off + c] + (convOut > 0f ? convOut : 0f);
        }
        layerNormInPlace(hB, off, hiddenDim, layer.lnGamma, layer.lnBeta);
      }
      float[] tmp = hA;
      hA = hB;
      hB = tmp;
    }

    // 3. Batched emission linear projection: emissions[t] = W_emit * hA[t] + b_emit
    emitWCompute.matMulAddBiasBatch(
        hA, 0, emitB, s.emissions, 0, n, s.e0, s.e1, s.e2, s.e3);
  }

  private void buildTokenInput(
      NerFeatureExtractor.NerTokenFeatures f, float[] dst, int off, Scratch s) {
    int lemmaId = lookup(lemmaToId, f.lemmaLower(), 1);
    lemmaEmb.rowToFloat(lemmaId, dst, off);
    off += config.lemmaDim();

    int wordId = lookup(wordToId, f.wordLower(), 1);
    wordEmb.rowToFloat(wordId, dst, off);
    off += config.wordDim();

    computeCharCnn(f.surface(), dst, off, s);
    off += CHAR_KERNELS.length * config.charFilters();

    int shapeId = Math.max(0, Math.min(NerFeatureExtractor.NUM_SHAPES - 1, f.shapeId()));
    shapeEmb.rowToFloat(shapeId, dst, off);
    off += config.shapeDim();

    int posId = lookup(posToId, f.pos(), 0);
    posEmb.rowToFloat(posId, dst, off);
    off += config.posDim();

    int secPosId = lookup(secPosToId, f.secPos(), 0);
    secPosEmb.rowToFloat(secPosId, dst, off);
    off += config.secPosDim();

    int caseId = lookup(caseToId, f.caseTag(), 0);
    caseEmb.rowToFloat(caseId, dst, off);
    off += config.caseDim();

    int lexHintId = Math.max(0, Math.min(NerFeatureExtractor.NUM_LEX_HINTS - 1, f.lexHintId()));
    lexHintEmb.rowToFloat(lexHintId, dst, off);
  }

  /**
   * Multi-scale CharCNN ({@code k = 2, 3, 4}) over original-case surface characters, matching
   * PyTorch {@code nn.Conv1d} + ReLU + max-over-time pooling bit-for-bit.
   */
  private void computeCharCnn(String surface, float[] dst, int dstOff, Scratch s) {
    int filters = config.charFilters();
    int totalOut = CHAR_KERNELS.length * filters;
    int rawLen = surface == null ? 0 : surface.length();
    if (rawLen == 0) {
      Arrays.fill(dst, dstOff, dstOff + totalOut, 0f);
      return;
    }

    int maxLen = config.maxCharLen();
    int charDim = config.charDim();
    int maxK = CHAR_KERNELS[CHAR_KERNELS.length - 1];

    // Fill char embedding sequence [0..len) by Unicode code point (matches Python len(surf)
    // bit-for-bit on supplementary characters / emojis) and [len..paddedLen) with <PAD> (0).
    int[] fastTable = fastCharToId;
    IntIntMap extraTable = extraCharToId;
    int len = 0;
    for (int i = 0; i < rawLen && len < maxLen; ) {
      char c0 = surface.charAt(i);
      int cp;
      if (Character.isHighSurrogate(c0) && i + 1 < rawLen) {
        cp = surface.codePointAt(i);
        i += 2;
      } else {
        cp = c0;
        i++;
      }
      int id;
      if (cp < FAST_CHAR_TABLE_SIZE) {
        id = fastTable[cp];
      } else {
        int found = extraTable == null ? IntIntMap.NO_RESULT : extraTable.get(cp);
        id = found == IntIntMap.NO_RESULT ? 1 : found;
      }
      charEmb.rowToFloat(id, s.charSeq, len * charDim);
      len++;
    }
    int paddedLen = Math.max(len, maxK);
    for (int i = len; i < paddedLen; i++) {
      charEmb.rowToFloat(0, s.charSeq, i * charDim);
    }

    for (int ki = 0; ki < CHAR_KERNELS.length; ki++) {
      int k = CHAR_KERNELS[ki];
      int effLen = Math.max(len, k);
      int numWindows = effLen - k + 1;
      charConvWCompute[ki].charCnnMaxPool(
          s.charSeq,
          charDim,
          numWindows,
          charConvB[ki],
          dst,
          dstOff + ki * filters,
          s.c0,
          s.c1,
          s.c2,
          s.c3);
    }
  }

  private static void layerNormInPlace(
      float[] vec, int off, int dim, float[] gamma, float[] beta) {
    float sum = 0f;
    for (int i = 0; i < dim; i++) {
      sum += vec[off + i];
    }
    float mean = sum / dim;
    float varSum = 0f;
    for (int i = 0; i < dim; i++) {
      float d = vec[off + i] - mean;
      varSum += d * d;
    }
    float invStd = (float) (1.0 / Math.sqrt(varSum / dim + LAYER_NORM_EPS));
    for (int i = 0; i < dim; i++) {
      vec[off + i] = (vec[off + i] - mean) * invStd * gamma[i] + beta[i];
    }
  }

  /** Fused {@code ReLU(LayerNorm(vec))} avoiding a second pass over {@code vec}. */
  private static void layerNormReluInPlace(
      float[] vec, int off, int dim, float[] gamma, float[] beta) {
    float sum = 0f;
    for (int i = 0; i < dim; i++) {
      sum += vec[off + i];
    }
    float mean = sum / dim;
    float varSum = 0f;
    for (int i = 0; i < dim; i++) {
      float d = vec[off + i] - mean;
      varSum += d * d;
    }
    float invStd = (float) (1.0 / Math.sqrt(varSum / dim + LAYER_NORM_EPS));
    for (int i = 0; i < dim; i++) {
      float v = (vec[off + i] - mean) * invStd * gamma[i] + beta[i];
      vec[off + i] = v > 0f ? v : 0f;
    }
  }

  private static int lookup(UIntValueMap<String> map, String key, int unkId) {
    if (key == null) {
      return unkId;
    }
    int id = map.get(key);
    return id < 0 ? unkId : id;
  }

  private static UIntValueMap<String> buildIndex(String[] vocab) {
    UIntValueMap<String> map = new UIntValueMap<>(Math.max(4, vocab.length));
    for (int i = 0; i < vocab.length; i++) {
      if (vocab[i] != null) {
        map.put(vocab[i], i);
      }
    }
    return map;
  }

  private static IntIntMap buildCharIndex(String[] vocab, int[] fastTable) {
    IntIntMap extra = null;
    for (int i = 2; i < vocab.length; i++) {
      String s = vocab[i];
      if (s != null && !s.isEmpty() && s.codePointCount(0, s.length()) == 1) {
        int cp = s.codePointAt(0);
        if (cp < FAST_CHAR_TABLE_SIZE) {
          fastTable[cp] = i;
        } else {
          if (extra == null) {
            extra = new IntIntMap();
          }
          extra.put(cp, i);
        }
      }
    }
    return extra;
  }

  // ==================== Serialization (ZNER v1) ====================

  public static IdcnnCrfNerModel load(Path path) throws IOException {
    try (InputStream is = Files.newInputStream(path)) {
      return load(is);
    }
  }

  public static IdcnnCrfNerModel load(InputStream rawStream) throws IOException {
    BufferedInputStream bis = new BufferedInputStream(rawStream, 65536);
    bis.mark(2);
    int b0 = bis.read();
    int b1 = bis.read();
    bis.reset();
    InputStream inStream =
        (b0 == 0x1F && b1 == 0x8B) ? new GZIPInputStream(bis, 65536) : bis;

    DataInputStream in = new DataInputStream(new BufferedInputStream(inStream, 65536));
    int magic = in.readInt();
    if (magic != MAGIC) {
      throw new IOException(
          String.format("Invalid ZNER magic header: 0x%08X (expected 0x%08X)", magic, MAGIC));
    }
    int version = in.readInt();
    if (version != FORMAT_VERSION) {
      throw new IOException("Unsupported ZNER format version: " + version);
    }

    int lemmaDim = readPositiveInt(in, "lemmaDim");
    int wordDim = readPositiveInt(in, "wordDim");
    int charDim = readPositiveInt(in, "charDim");
    int charFilters = readPositiveInt(in, "charFilters");
    int maxCharLen = readPositiveInt(in, "maxCharLen");
    int shapeDim = readPositiveInt(in, "shapeDim");
    int posDim = readPositiveInt(in, "posDim");
    int secPosDim = readPositiveInt(in, "secPosDim");
    int caseDim = readPositiveInt(in, "caseDim");
    int lexHintDim = readPositiveInt(in, "lexHintDim");
    int hiddenDim = readPositiveInt(in, "hiddenDim");
    int numLayers = readNonNegativeInt(in, "numLayers");
    int[] dilations = new int[numLayers];
    for (int i = 0; i < numLayers; i++) {
      dilations[i] = readPositiveInt(in, "dilations[" + i + "]");
    }
    Config cfg = new Config(
        lemmaDim,
        wordDim,
        charDim,
        charFilters,
        maxCharLen,
        shapeDim,
        posDim,
        secPosDim,
        caseDim,
        lexHintDim,
        hiddenDim,
        dilations);

    String[] idToLemma = readVocab(in, "lemmaVocab", 2);
    String[] idToWord = readVocab(in, "wordVocab", 2);
    String[] idToChar = readVocab(in, "charVocab", 2);
    String[] idToPos = readVocab(in, "posVocab", 1);
    String[] idToSecPos = readVocab(in, "secPosVocab", 1);
    String[] idToCase = readVocab(in, "caseVocab", 1);
    String[] idToTag = readVocab(in, "tagVocab", 1);

    QuantizedMatrix lemmaEmb = checkShape("lemmaEmb", QuantizedMatrix.read(in), idToLemma.length, lemmaDim);
    QuantizedMatrix wordEmb = checkShape("wordEmb", QuantizedMatrix.read(in), idToWord.length, wordDim);
    QuantizedMatrix charEmb = checkShape("charEmb", QuantizedMatrix.read(in), idToChar.length, charDim);
    QuantizedMatrix shapeEmb = checkShape("shapeEmb", QuantizedMatrix.read(in), NerFeatureExtractor.NUM_SHAPES, shapeDim);
    QuantizedMatrix posEmb = checkShape("posEmb", QuantizedMatrix.read(in), idToPos.length, posDim);
    QuantizedMatrix secPosEmb = checkShape("secPosEmb", QuantizedMatrix.read(in), idToSecPos.length, secPosDim);
    QuantizedMatrix caseEmb = checkShape("caseEmb", QuantizedMatrix.read(in), idToCase.length, caseDim);
    QuantizedMatrix lexHintEmb = checkShape("lexHintEmb", QuantizedMatrix.read(in), NerFeatureExtractor.NUM_LEX_HINTS, lexHintDim);

    QuantizedMatrix[] charConvW = new QuantizedMatrix[CHAR_KERNELS.length];
    float[][] charConvB = new float[CHAR_KERNELS.length][];
    for (int i = 0; i < CHAR_KERNELS.length; i++) {
      int k = CHAR_KERNELS[i];
      charConvW[i] = checkShape("charConvW[" + k + "]", QuantizedMatrix.read(in), charFilters, k * charDim);
      charConvB[i] = readFloatArray(in, charFilters);
    }

    QuantizedMatrix inProjW = checkShape("inProjW", QuantizedMatrix.read(in), hiddenDim, cfg.inputDim());
    float[] inProjB = readFloatArray(in, hiddenDim);
    float[] inLnGamma = readFloatArray(in, hiddenDim);
    float[] inLnBeta = readFloatArray(in, hiddenDim);

    DilatedConvLayer[] layers = new DilatedConvLayer[numLayers];
    for (int i = 0; i < numLayers; i++) {
      QuantizedMatrix wLeft = checkShape("conv[" + i + "].wLeft", QuantizedMatrix.read(in), hiddenDim, hiddenDim);
      QuantizedMatrix wMid = checkShape("conv[" + i + "].wMid", QuantizedMatrix.read(in), hiddenDim, hiddenDim);
      QuantizedMatrix wRight = checkShape("conv[" + i + "].wRight", QuantizedMatrix.read(in), hiddenDim, hiddenDim);
      float[] bias = readFloatArray(in, hiddenDim);
      float[] lnGamma = readFloatArray(in, hiddenDim);
      float[] lnBeta = readFloatArray(in, hiddenDim);
      // Drop packed INT8 copies on load() to save RAM; compute views are unpacked FP32.
      layers[i] = new DilatedConvLayer(
          dilations[i], wLeft, wMid, wRight, bias, lnGamma, lnBeta, false);
    }

    int numTags = idToTag.length;
    QuantizedMatrix emitW = checkShape("emitW", QuantizedMatrix.read(in), numTags, hiddenDim);
    float[] emitB = readFloatArray(in, numTags);

    float[] crfTransitions = readFloatArray(in, numTags * numTags);
    float[] crfStart = readFloatArray(in, numTags);
    float[] crfEnd = readFloatArray(in, numTags);
    BioesViterbiCrf crf = new BioesViterbiCrf(idToTag, crfTransitions, crfStart, crfEnd);

    return new IdcnnCrfNerModel(
        cfg,
        idToLemma,
        idToWord,
        idToChar,
        idToPos,
        idToSecPos,
        idToCase,
        lemmaEmb,
        wordEmb,
        charEmb,
        shapeEmb,
        posEmb,
        secPosEmb,
        caseEmb,
        lexHintEmb,
        charConvW,
        charConvB,
        inProjW,
        inProjB,
        inLnGamma,
        inLnBeta,
        layers,
        emitW,
        emitB,
        crf,
        false);
  }

  public void save(Path path) throws IOException {
    boolean gzip = path.toString().endsWith(".gz");
    try (OutputStream os = Files.newOutputStream(path);
        OutputStream out = gzip ? new GZIPOutputStream(os) : os) {
      save(out);
    }
  }

  public void save(OutputStream rawOut) throws IOException {
    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(rawOut, 65536));
    out.writeInt(MAGIC);
    out.writeInt(FORMAT_VERSION);

    out.writeInt(config.lemmaDim());
    out.writeInt(config.wordDim());
    out.writeInt(config.charDim());
    out.writeInt(config.charFilters());
    out.writeInt(config.maxCharLen());
    out.writeInt(config.shapeDim());
    out.writeInt(config.posDim());
    out.writeInt(config.secPosDim());
    out.writeInt(config.caseDim());
    out.writeInt(config.lexHintDim());
    out.writeInt(config.hiddenDim());
    out.writeInt(config.numLayers());
    for (int d : config.dilations()) {
      out.writeInt(d);
    }

    writeVocab(out, idToLemma);
    writeVocab(out, idToWord);
    writeVocab(out, idToChar);
    writeVocab(out, idToPos);
    writeVocab(out, idToSecPos);
    writeVocab(out, idToCase);
    writeVocab(out, crf.getIdToTag());

    lemmaEmb.write(out);
    wordEmb.write(out);
    charEmb.write(out);
    shapeEmb.write(out);
    posEmb.write(out);
    secPosEmb.write(out);
    caseEmb.write(out);
    lexHintEmb.write(out);

    for (int i = 0; i < CHAR_KERNELS.length; i++) {
      QuantizedMatrix w =
          charConvWStored != null ? charConvWStored[i] : charConvWCompute[i].toRowMajorFloat();
      w.write(out);
      writeFloatArray(out, charConvB[i]);
    }

    QuantizedMatrix inW = inProjWStored != null ? inProjWStored : inProjWCompute.toRowMajorFloat();
    inW.write(out);
    writeFloatArray(out, inProjB);
    writeFloatArray(out, inLnGamma);
    writeFloatArray(out, inLnBeta);

    for (DilatedConvLayer layer : convLayers) {
      (layer.wLeftStored != null ? layer.wLeftStored : layer.wLeftCompute.toRowMajorFloat()).write(out);
      (layer.wMidStored != null ? layer.wMidStored : layer.wMidCompute.toRowMajorFloat()).write(out);
      (layer.wRightStored != null ? layer.wRightStored : layer.wRightCompute.toRowMajorFloat()).write(out);
      writeFloatArray(out, layer.bias);
      writeFloatArray(out, layer.lnGamma);
      writeFloatArray(out, layer.lnBeta);
    }

    QuantizedMatrix emW = emitWStored != null ? emitWStored : emitWCompute.toRowMajorFloat();
    emW.write(out);
    writeFloatArray(out, emitB);

    writeFloatArray(out, crf.getTransitions());
    writeFloatArray(out, crf.getStartTransitions());
    writeFloatArray(out, crf.getEndTransitions());
    out.flush();
  }

  private static int readPositiveInt(DataInputStream in, String name) throws IOException {
    int v = in.readInt();
    if (v <= 0) {
      throw new IOException("Expected positive ZNER header field " + name + ", got " + v);
    }
    return v;
  }

  private static int readNonNegativeInt(DataInputStream in, String name) throws IOException {
    int v = in.readInt();
    if (v < 0) {
      throw new IOException("Expected non-negative ZNER header field " + name + ", got " + v);
    }
    return v;
  }

  private static QuantizedMatrix checkShape(
      String name, QuantizedMatrix m, int expectedRows, int expectedCols) throws IOException {
    if (m.rows != expectedRows || m.cols != expectedCols) {
      throw new IOException(
          "ZNER matrix " + name + " shape mismatch: expected "
              + expectedRows + "x" + expectedCols + ", got " + m.rows + "x" + m.cols);
    }
    return m;
  }

  /** Reads length-prefixed standard UTF-8 vocabulary entries (handles emojis & supplementary Unicode). */
  private static String[] readVocab(DataInputStream in, String name, int minSize)
      throws IOException {
    int size = in.readInt();
    if (size < minSize) {
      throw new IOException("Invalid ZNER vocab " + name + " size: " + size + " (min " + minSize + ")");
    }
    String[] vocab = new String[size];
    for (int i = 0; i < size; i++) {
      int byteLen = in.readInt();
      if (byteLen < 0 || byteLen > MAX_UTF8_STRING_BYTES) {
        throw new IOException(
            "Invalid UTF-8 byte length " + byteLen + " in ZNER vocab " + name + "[" + i + "]");
      }
      byte[] bytes = new byte[byteLen];
      in.readFully(bytes);
      vocab[i] = new String(bytes, StandardCharsets.UTF_8);
    }
    return vocab;
  }

  /** Writes length-prefixed standard UTF-8 vocabulary entries matching {@code model_zner.py}. */
  private static void writeVocab(DataOutputStream out, String[] vocab) throws IOException {
    out.writeInt(vocab.length);
    for (String s : vocab) {
      byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
      out.writeInt(bytes.length);
      out.write(bytes);
    }
  }

  private static float[] readFloatArray(DataInputStream in, int len) throws IOException {
    float[] arr = new float[len];
    for (int i = 0; i < len; i++) {
      arr[i] = in.readFloat();
    }
    return arr;
  }

  private static void writeFloatArray(DataOutputStream out, float[] arr) throws IOException {
    for (float v : arr) {
      out.writeFloat(v);
    }
  }

  // ==================== Thread-local scratch buffers ====================

  private static final class Scratch {
    float[] tokenFeats = new float[0];
    float[] charSeq = new float[0];
    float[] hA = new float[0];
    float[] hB = new float[0];
    float[] emissions = new float[0];
    // 0-based SIMD accumulation buffers (distinct arrays so HotSpot C2 proves zero aliasing)
    float[] b0 = new float[0];
    float[] b1 = new float[0];
    float[] b2 = new float[0];
    float[] b3 = new float[0];
    float[] c0 = new float[0];
    float[] c1 = new float[0];
    float[] c2 = new float[0];
    float[] c3 = new float[0];
    float[] e0 = new float[0];
    float[] e1 = new float[0];
    float[] e2 = new float[0];
    float[] e3 = new float[0];
    float[] dpPrev = new float[0];
    float[] dpCurr = new float[0];
    int[] backptr = new int[0];
    int[] decodedTags = new int[0];

    void ensure(int seqLen, Config cfg, int numTags) {
      int featTotal = seqLen * cfg.inputDim();
      if (tokenFeats.length < featTotal) {
        tokenFeats = new float[featTotal];
      }
      int charSeqLen = Math.max(cfg.maxCharLen(), CHAR_KERNELS[CHAR_KERNELS.length - 1]) * cfg.charDim();
      if (charSeq.length < charSeqLen) {
        charSeq = new float[charSeqLen];
      }
      int hiddenDim = cfg.hiddenDim();
      int hiddenTotal = seqLen * hiddenDim;
      if (hA.length < hiddenTotal) {
        hA = new float[hiddenTotal];
        hB = new float[hiddenTotal];
      }
      if (b0.length != hiddenDim) {
        b0 = new float[hiddenDim];
        b1 = new float[hiddenDim];
        b2 = new float[hiddenDim];
        b3 = new float[hiddenDim];
      }
      int filters = cfg.charFilters();
      if (c0.length != filters) {
        c0 = new float[filters];
        c1 = new float[filters];
        c2 = new float[filters];
        c3 = new float[filters];
      }
      if (e0.length != numTags) {
        e0 = new float[numTags];
        e1 = new float[numTags];
        e2 = new float[numTags];
        e3 = new float[numTags];
      }
      int emitTotal = seqLen * numTags;
      if (emissions.length < emitTotal) {
        emissions = new float[emitTotal];
        backptr = new int[emitTotal];
      }
      if (dpPrev.length < numTags) {
        dpPrev = new float[numTags];
        dpCurr = new float[numTags];
      }
      if (decodedTags.length < seqLen) {
        decodedTags = new int[seqLen];
      }
    }
  }
}
