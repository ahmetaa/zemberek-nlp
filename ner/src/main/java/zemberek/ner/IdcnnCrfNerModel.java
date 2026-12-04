package zemberek.ner;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import zemberek.core.math.QuantizedMatrix;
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
    public final QuantizedMatrix wLeft;   // [hiddenDim, hiddenDim] (stored/serialized)
    public final QuantizedMatrix wMid;    // [hiddenDim, hiddenDim]
    public final QuantizedMatrix wRight;  // [hiddenDim, hiddenDim]
    public final float[] bias;            // [hiddenDim]
    public final float[] lnGamma;         // [hiddenDim]
    public final float[] lnBeta;          // [hiddenDim]

    // Unpacked FP32 compute views for fast register-blocked FMA inference
    final QuantizedMatrix wLeftCompute;
    final QuantizedMatrix wMidCompute;
    final QuantizedMatrix wRightCompute;

    public DilatedConvLayer(
        int dilation,
        QuantizedMatrix wLeft,
        QuantizedMatrix wMid,
        QuantizedMatrix wRight,
        float[] bias,
        float[] lnGamma,
        float[] lnBeta) {
      this.dilation = dilation;
      this.wLeft = wLeft;
      this.wMid = wMid;
      this.wRight = wRight;
      this.bias = bias;
      this.lnGamma = lnGamma;
      this.lnBeta = lnBeta;
      this.wLeftCompute = wLeft.unpackToFloat();
      this.wMidCompute = wMid.unpackToFloat();
      this.wRightCompute = wRight.unpackToFloat();
    }
  }

  final Config config;

  // Vocabularies
  final String[] idToLemma;
  final Map<String, Integer> lemmaToId;
  final String[] idToWord;
  final Map<String, Integer> wordToId;
  final String[] idToChar;
  final Map<Character, Integer> charToId;
  final String[] idToPos;
  final Map<String, Integer> posToId;
  final String[] idToSecPos;
  final Map<String, Integer> secPosToId;
  final String[] idToCase;
  final Map<String, Integer> caseToId;

  // Embedding tables (kept in native storage format for low RAM footprint)
  final QuantizedMatrix lemmaEmb;
  final QuantizedMatrix wordEmb;
  final QuantizedMatrix charEmb;
  final QuantizedMatrix shapeEmb;
  final QuantizedMatrix posEmb;
  final QuantizedMatrix secPosEmb;
  final QuantizedMatrix caseEmb;
  final QuantizedMatrix lexHintEmb;

  // CharCNN k=2,3,4
  final QuantizedMatrix[] charConvW;
  final QuantizedMatrix[] charConvWCompute;
  final float[][] charConvB;

  // Input projection + LayerNorm
  final QuantizedMatrix inProjW;
  final QuantizedMatrix inProjWCompute;
  final float[] inProjB;
  final float[] inLnGamma;
  final float[] inLnBeta;

  // Stacked dilated residual blocks
  final DilatedConvLayer[] convLayers;

  // Emission head
  final QuantizedMatrix emitW;
  final QuantizedMatrix emitWCompute;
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
    this.config = config;
    this.idToLemma = idToLemma;
    this.lemmaToId = buildIndex(idToLemma);
    this.idToWord = idToWord;
    this.wordToId = buildIndex(idToWord);
    this.idToChar = idToChar;
    this.charToId = buildCharIndex(idToChar);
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

    this.charConvW = charConvW;
    this.charConvWCompute = new QuantizedMatrix[charConvW.length];
    for (int i = 0; i < charConvW.length; i++) {
      this.charConvWCompute[i] = charConvW[i].unpackToFloat();
    }
    this.charConvB = charConvB;

    this.inProjW = inProjW;
    this.inProjWCompute = inProjW.unpackToFloat();
    this.inProjB = inProjB;
    this.inLnGamma = inLnGamma;
    this.inLnBeta = inLnBeta;

    this.convLayers = convLayers;

    this.emitW = emitW;
    this.emitWCompute = emitW.unpackToFloat();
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
    Scratch s = scratchLocal.get();
    s.ensure(n, config, crf.numTags());

    computeEmissionsInto(features, s);
    crf.decode(s.emissions, n, s.decodedTags, s.dpPrev, s.dpCurr, s.backptr);

    List<Token> tokens = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      tokens.add(features.get(i).token());
    }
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
    int hiddenDim = config.hiddenDim();
    int numTags = crf.numTags();

    // 1. Build token embeddings and project to hiddenDim: h = ReLU(LayerNorm(W_in * x + b_in))
    float[] hA = s.hA;
    float[] hB = s.hB;
    for (int t = 0; t < n; t++) {
      buildTokenInput(features.get(t), s);
      int hOff = t * hiddenDim;
      inProjWCompute.matVecAddBias(s.tokenFeat, 0, inProjB, hA, hOff);
      layerNormInPlace(hA, hOff, hiddenDim, inLnGamma, inLnBeta);
      reluInPlace(hA, hOff, hiddenDim);
    }

    // 2. Stacked dilated 1D residual convolution layers
    for (DilatedConvLayer layer : convLayers) {
      int d = layer.dilation;
      float[] bias = layer.bias;
      // Initialize conv output buffer hB with bias
      for (int t = 0; t < n; t++) {
        System.arraycopy(bias, 0, hB, t * hiddenDim, hiddenDim);
      }
      // Center kernel (offset 0): hB[t] += W_mid * hA[t]
      layer.wMidCompute.matMulAccumulateBatch(hA, 0, hB, 0, n);
      // Left and right dilated taps:
      // hB[t] += W_left * hA[t - d]  for t in [d, n)
      // hB[t] += W_right * hA[t + d] for t in [0, n - d)
      if (n > d) {
        int count = n - d;
        layer.wLeftCompute.matMulAccumulateBatch(hA, 0, hB, d, count);
        layer.wRightCompute.matMulAccumulateBatch(hA, d, hB, 0, count);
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
      // Swap buffers
      float[] tmp = hA;
      hA = hB;
      hB = tmp;
    }

    // 3. Emission linear projection: emissions[t] = W_emit * hA[t] + b_emit
    for (int t = 0; t < n; t++) {
      emitWCompute.matVecAddBias(hA, t * hiddenDim, emitB, s.emissions, t * numTags);
    }
  }

  private void buildTokenInput(NerFeatureExtractor.NerTokenFeatures f, Scratch s) {
    float[] dst = s.tokenFeat;
    int off = 0;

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

    int len = Math.min(rawLen, config.maxCharLen());
    int charDim = config.charDim();
    int maxK = CHAR_KERNELS[CHAR_KERNELS.length - 1];
    int paddedLen = Math.max(len, maxK);

    // Fill char embedding sequence [0..len) from surface chars and [len..paddedLen) with <PAD> (0)
    for (int i = 0; i < len; i++) {
      Integer cid = charToId.get(surface.charAt(i));
      int id = cid == null ? 1 : cid;
      charEmb.rowToFloat(id, s.charSeq, i * charDim);
    }
    for (int i = len; i < paddedLen; i++) {
      charEmb.rowToFloat(0, s.charSeq, i * charDim);
    }

    for (int ki = 0; ki < CHAR_KERNELS.length; ki++) {
      int k = CHAR_KERNELS[ki];
      int effLen = Math.max(len, k);
      int numWindows = effLen - k + 1;
      int outOff = dstOff + ki * filters;
      Arrays.fill(dst, outOff, outOff + filters, Float.NEGATIVE_INFINITY);
      QuantizedMatrix w = charConvWCompute[ki];
      float[] b = charConvB[ki];

      for (int pos = 0; pos < numWindows; pos++) {
        // Window is already contiguous in s.charSeq at offset pos * charDim of length k * charDim!
        w.matVecAddBias(s.charSeq, pos * charDim, b, s.charConvOut, 0);
        for (int f = 0; f < filters; f++) {
          float v = s.charConvOut[f];
          if (v < 0f) {
            v = 0f;
          }
          if (v > dst[outOff + f]) {
            dst[outOff + f] = v;
          }
        }
      }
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

  private static void reluInPlace(float[] vec, int off, int dim) {
    for (int i = 0; i < dim; i++) {
      if (vec[off + i] < 0f) {
        vec[off + i] = 0f;
      }
    }
  }

  private static int lookup(Map<String, Integer> map, String key, int unkId) {
    if (key == null) {
      return unkId;
    }
    Integer id = map.get(key);
    return id == null ? unkId : id;
  }

  private static Map<String, Integer> buildIndex(String[] vocab) {
    Map<String, Integer> map = new HashMap<>(vocab.length * 2);
    for (int i = 0; i < vocab.length; i++) {
      map.put(vocab[i], i);
    }
    return map;
  }

  private static Map<Character, Integer> buildCharIndex(String[] vocab) {
    Map<Character, Integer> map = new HashMap<>(vocab.length * 2);
    for (int i = 2; i < vocab.length; i++) {
      String s = vocab[i];
      if (s != null && s.length() == 1) {
        map.put(s.charAt(0), i);
      }
    }
    return map;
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

    int lemmaDim = in.readInt();
    int wordDim = in.readInt();
    int charDim = in.readInt();
    int charFilters = in.readInt();
    int maxCharLen = in.readInt();
    int shapeDim = in.readInt();
    int posDim = in.readInt();
    int secPosDim = in.readInt();
    int caseDim = in.readInt();
    int lexHintDim = in.readInt();
    int hiddenDim = in.readInt();
    int numLayers = in.readInt();
    int[] dilations = new int[numLayers];
    for (int i = 0; i < numLayers; i++) {
      dilations[i] = in.readInt();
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

    String[] idToLemma = readVocab(in);
    String[] idToWord = readVocab(in);
    String[] idToChar = readVocab(in);
    String[] idToPos = readVocab(in);
    String[] idToSecPos = readVocab(in);
    String[] idToCase = readVocab(in);
    String[] idToTag = readVocab(in);

    QuantizedMatrix lemmaEmb = QuantizedMatrix.read(in);
    QuantizedMatrix wordEmb = QuantizedMatrix.read(in);
    QuantizedMatrix charEmb = QuantizedMatrix.read(in);
    QuantizedMatrix shapeEmb = QuantizedMatrix.read(in);
    QuantizedMatrix posEmb = QuantizedMatrix.read(in);
    QuantizedMatrix secPosEmb = QuantizedMatrix.read(in);
    QuantizedMatrix caseEmb = QuantizedMatrix.read(in);
    QuantizedMatrix lexHintEmb = QuantizedMatrix.read(in);

    QuantizedMatrix[] charConvW = new QuantizedMatrix[CHAR_KERNELS.length];
    float[][] charConvB = new float[CHAR_KERNELS.length][];
    for (int i = 0; i < CHAR_KERNELS.length; i++) {
      charConvW[i] = QuantizedMatrix.read(in);
      charConvB[i] = readFloatArray(in, charFilters);
    }

    QuantizedMatrix inProjW = QuantizedMatrix.read(in);
    float[] inProjB = readFloatArray(in, hiddenDim);
    float[] inLnGamma = readFloatArray(in, hiddenDim);
    float[] inLnBeta = readFloatArray(in, hiddenDim);

    DilatedConvLayer[] layers = new DilatedConvLayer[numLayers];
    for (int i = 0; i < numLayers; i++) {
      QuantizedMatrix wLeft = QuantizedMatrix.read(in);
      QuantizedMatrix wMid = QuantizedMatrix.read(in);
      QuantizedMatrix wRight = QuantizedMatrix.read(in);
      float[] bias = readFloatArray(in, hiddenDim);
      float[] lnGamma = readFloatArray(in, hiddenDim);
      float[] lnBeta = readFloatArray(in, hiddenDim);
      layers[i] = new DilatedConvLayer(
          dilations[i], wLeft, wMid, wRight, bias, lnGamma, lnBeta);
    }

    QuantizedMatrix emitW = QuantizedMatrix.read(in);
    float[] emitB = readFloatArray(in, idToTag.length);

    int numTags = idToTag.length;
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
        crf);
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
      charConvW[i].write(out);
      writeFloatArray(out, charConvB[i]);
    }

    inProjW.write(out);
    writeFloatArray(out, inProjB);
    writeFloatArray(out, inLnGamma);
    writeFloatArray(out, inLnBeta);

    for (DilatedConvLayer layer : convLayers) {
      layer.wLeft.write(out);
      layer.wMid.write(out);
      layer.wRight.write(out);
      writeFloatArray(out, layer.bias);
      writeFloatArray(out, layer.lnGamma);
      writeFloatArray(out, layer.lnBeta);
    }

    emitW.write(out);
    writeFloatArray(out, emitB);

    writeFloatArray(out, crf.getTransitions());
    writeFloatArray(out, crf.getStartTransitions());
    writeFloatArray(out, crf.getEndTransitions());
    out.flush();
  }

  private static String[] readVocab(DataInputStream in) throws IOException {
    int size = in.readInt();
    if (size < 0) {
      throw new IOException("Negative vocab size: " + size);
    }
    String[] vocab = new String[size];
    for (int i = 0; i < size; i++) {
      vocab[i] = in.readUTF();
    }
    return vocab;
  }

  private static void writeVocab(DataOutputStream out, String[] vocab) throws IOException {
    out.writeInt(vocab.length);
    for (String s : vocab) {
      out.writeUTF(s);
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
    float[] tokenFeat = new float[0];
    float[] charSeq = new float[0];
    float[] charConvOut = new float[0];
    float[] hA = new float[0];
    float[] hB = new float[0];
    float[] emissions = new float[0];
    float[] dpPrev = new float[0];
    float[] dpCurr = new float[0];
    int[] backptr = new int[0];
    int[] decodedTags = new int[0];

    void ensure(int seqLen, Config cfg, int numTags) {
      int inputDim = cfg.inputDim();
      if (tokenFeat.length < inputDim) {
        tokenFeat = new float[inputDim];
      }
      int charSeqLen = Math.max(cfg.maxCharLen(), CHAR_KERNELS[CHAR_KERNELS.length - 1]) * cfg.charDim();
      if (charSeq.length < charSeqLen) {
        charSeq = new float[charSeqLen];
      }
      if (charConvOut.length < cfg.charFilters()) {
        charConvOut = new float[cfg.charFilters()];
      }
      int hiddenTotal = seqLen * cfg.hiddenDim();
      if (hA.length < hiddenTotal) {
        hA = new float[hiddenTotal];
        hB = new float[hiddenTotal];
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
