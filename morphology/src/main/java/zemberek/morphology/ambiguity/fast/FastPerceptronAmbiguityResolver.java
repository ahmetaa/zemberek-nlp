package zemberek.morphology.ambiguity.fast;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import zemberek.core.collections.IntValueMap;
import zemberek.core.collections.UIntValueMap;
import zemberek.core.data.CompressedWeights;
import zemberek.core.data.WeightLookup;
import zemberek.core.data.Weights;
import zemberek.core.dynamic.Scorable;
import zemberek.core.turkish.PrimaryPos;
import zemberek.core.turkish.SecondaryPos;
import zemberek.morphology.ambiguity.AmbiguityResolver;
import zemberek.morphology.analysis.SentenceAnalysis;
import zemberek.morphology.analysis.SentenceWordAnalysis;
import zemberek.morphology.analysis.SingleAnalysis;
import zemberek.morphology.analysis.WordAnalysis;

/**
 * A high-throughput, factored Averaged Perceptron Morphological Ambiguity Resolver.
 * Evaluates candidate analyses using local structural morphotactic features, linguistic surface
 * rules, factored scoring prefixes, and multi-mode decoding (Viterbi, Beam Search, Greedy).
 */
public class FastPerceptronAmbiguityResolver implements AmbiguityResolver {

  public static final SingleAnalysis sentenceBegin = SingleAnalysis.unknown("<s>");
  public static final SingleAnalysis sentenceEnd = SingleAnalysis.unknown("</s>");

  public enum DecodeMode {
    VITERBI,
    BEAM,
    GREEDY
  }

  public static final DecodeMode DEFAULT_MODE = DecodeMode.VITERBI;
  public static final int DEFAULT_BEAM_SIZE = 8;
  public static final String DEFAULT_MODEL_RESOURCE = "/tr/ambiguity/model_15k_v25.bin";

  private static final class DefaultModelHolder {
    static final WeightLookup INSTANCE = loadDefaultModel();

    private static WeightLookup loadDefaultModel() {
      try {
        return loadLookupFromResource(DEFAULT_MODEL_RESOURCE);
      } catch (IOException e) {
        throw new RuntimeException(
            "Cannot initialize FastPerceptronAmbiguityResolver from resource "
                + DEFAULT_MODEL_RESOURCE,
            e);
      }
    }
  }

  private final FastDecoder decoder;

  public FastPerceptronAmbiguityResolver(
      WeightLookup model,
      FastFeatureExtractor extractor) {
    this.decoder = new FastDecoder(model, extractor);
  }

  public FastPerceptronAmbiguityResolver(WeightLookup model) {
    this(model, new FastFeatureExtractor(false));
  }

  public static FastPerceptronAmbiguityResolver createDefault() {
    return new FastPerceptronAmbiguityResolver(DefaultModelHolder.INSTANCE);
  }

  public static FastPerceptronAmbiguityResolver fromModelFile(Path modelFile) throws IOException {
    WeightLookup weights = CompressedWeights.isCompressed(modelFile)
        ? CompressedWeights.deserialize(modelFile)
        : Weights.loadFromFile(modelFile);
    return new FastPerceptronAmbiguityResolver(weights);
  }

  private static WeightLookup loadLookupFromResource(String resourcePath) throws IOException {
    return CompressedWeights.isCompressed(resourcePath)
        ? CompressedWeights.deserialize(resourcePath)
        : Weights.loadFromResource(resourcePath);
  }

  public static FastPerceptronAmbiguityResolver fromResource(String resourcePath) throws IOException {
    if (DEFAULT_MODEL_RESOURCE.equals(resourcePath)) {
      return createDefault();
    }
    return new FastPerceptronAmbiguityResolver(loadLookupFromResource(resourcePath));
  }

  public WeightLookup getModel() {
    return decoder.model;
  }

  public FastDecoder getDecoder() {
    return decoder;
  }

  public DecodeMode getDecodeMode() {
    return decoder.getDecodeMode();
  }

  public void setDecodeMode(DecodeMode mode) {
    decoder.setDecodeMode(mode);
  }

  public boolean isExactViterbi() {
    return decoder.isExactViterbi();
  }

  public void setExactViterbi() {
    decoder.setExactViterbi();
  }

  public void setBeamSize(int beamSize) {
    decoder.setBeamSize(beamSize);
  }

  public int getBeamSize() {
    return decoder.getBeamSize();
  }

  public void setGreedy(boolean greedy) {
    decoder.setGreedy(greedy);
  }

  public boolean isGreedy() {
    return decoder.isGreedy();
  }

  @Override
  public SentenceAnalysis disambiguate(String sentence, List<WordAnalysis> allAnalyses) {
    if (allAnalyses == null || allAnalyses.isEmpty()) {
      return new SentenceAnalysis(sentence, Collections.emptyList());
    }
    FastDecodeResult best = decoder.isGreedy()
        ? decoder.bestPathGreedy(allAnalyses)
        : decoder.bestPath(allAnalyses);
    List<SentenceWordAnalysis> list = new ArrayList<>(allAnalyses.size());
    for (int i = 0; i < allAnalyses.size(); i++) {
      WordAnalysis wordAnalysis = allAnalyses.get(i);
      SingleAnalysis analysis = best.bestParse.get(i);
      list.add(new SentenceWordAnalysis(analysis, wordAnalysis));
    }
    return new SentenceAnalysis(sentence, list);
  }

  // --- Internal Data Structures ---

  /**
   * Immutable, model-independent structural representation of a {@link SingleAnalysis}.
   * Canonicalizes inflectional group strings and single-group arrays across analyses, and avoids
   * retaining concatenated feature prefix strings by relying on multi-part MPHF lookups.
   */
  static final class AnalysisTemplate {
    private static final int L1_BITS = 13;
    private static final int L1_SIZE = 1 << L1_BITS; // 8,192 slots (2-way associative)
    private static final int L1_MASK = L1_SIZE - 1;
    private static final int L1_SHIFT = 64 - L1_BITS;
    private static final int MAX_ID_ENTRIES = 131_072;
    static final int OVERFLOW_ID_BIT = 0x100000;
    private static final AnalysisTemplate[] L1_CACHE = new AnalysisTemplate[L1_SIZE];

    private record GroupEntry(String ig, String igDash, String[] singleArray, int id) {
      GroupEntry(String ig, int id) {
        this(ig, ig + "-", new String[]{ig}, id);
      }
    }

    private static final ConcurrentHashMap<String, GroupEntry> GROUP_ENTRIES = new ConcurrentHashMap<>(4_096);
    private static final UIntValueMap<String> IG_JOINED_IDS = new UIntValueMap<>(4_096);
    private static final UIntValueMap<String> RIG_IDS = new UIntValueMap<>(16_384);

    private static final AtomicInteger NEXT_GROUP_ID = new AtomicInteger(1);
    private static final AtomicInteger NEXT_RIG_ID = new AtomicInteger(1);

    static final String[] F20_PREFIXES = new String[16];
    static final String[] F22_KEYS = new String[16];

    static {
      for (int i = 0; i < 16; i++) {
        F20_PREFIXES[i] = "20:" + i + "-";
        F22_KEYS[i] = "22:" + i;
      }
    }

    static final AnalysisTemplate BEGIN_TEMPLATE = new AnalysisTemplate(sentenceBegin);
    static final AnalysisTemplate END_TEMPLATE = new AnalysisTemplate(sentenceEnd);

    private static GroupEntry internGroup(String ig) {
      GroupEntry existing = GROUP_ENTRIES.get(ig);
      if (existing != null) {
        return existing;
      }
      if (GROUP_ENTRIES.size() < MAX_ID_ENTRIES) {
        GroupEntry created = new GroupEntry(ig, NEXT_GROUP_ID.getAndIncrement());
        GroupEntry prev = GROUP_ENTRIES.putIfAbsent(ig, created);
        return prev != null ? prev : created;
      }
      return new GroupEntry(ig, (ig.hashCode() & 0x0FFFFF) | OVERFLOW_ID_BIT);
    }

    private static synchronized int assignId(UIntValueMap<String> map, AtomicInteger counter, String key) {
      int existing = map.get(key);
      if (existing >= 0) {
        return existing;
      }
      if (map.size() < MAX_ID_ENTRIES) {
        int created = counter.getAndIncrement();
        map.put(key, created);
        return created;
      }
      return (key.hashCode() & 0x0FFFFF) | OVERFLOW_ID_BIT;
    }

    static final byte CASE_NONE = 0;
    static final byte CASE_UPPER = 1;
    static final byte CASE_LOWER = 2;

    static byte firstCharCase(String surface) {
      if (surface == null || surface.isEmpty()) {
        return CASE_NONE;
      }
      char c = surface.charAt(0);
      if (Character.isUpperCase(c)) {
        return CASE_UPPER;
      }
      if (Character.isLowerCase(c)) {
        return CASE_LOWER;
      }
      return CASE_NONE;
    }

    final SingleAnalysis sa;
    final String lemma;
    final String[] igsArray;
    final String rIg;
    final String lastGroupDash;
    final boolean isVerb;
    final boolean isNonBeginVerb;
    final boolean isEndOrDot;
    final boolean isProperNoun;
    final byte defaultFirstCharCase;

    final int lastGroupId;
    final int igJoinedId;
    final int rIgId;
    final int biStateId;

    private AnalysisTemplate(SingleAnalysis sa) {
      this.sa = sa;
      String igJoined;
      String surface;
      boolean isSpecial;
      if (sa == sentenceBegin || sa == sentenceEnd) {
        String tok = (sa == sentenceBegin) ? "<s>" : "</s>";
        GroupEntry g = internGroup(tok);
        this.lemma = tok;
        this.igsArray = g.singleArray;
        igJoined = g.ig;
        this.rIg = tok + "+" + tok;
        this.lastGroupDash = g.igDash;
        this.lastGroupId = g.id;
        surface = tok;
        isSpecial = true;
      } else {
        String rawLemma = sa.getDictionaryItem().lemma;
        this.lemma = rawLemma != null ? rawLemma : "";
        SecondaryPos secPos = sa.getDictionaryItem().secondaryPos;
        String sp = secPos == SecondaryPos.None ? "" : secPos.name();

        int groupCount = sa.groupCount();
        if (groupCount == 1) {
          String s = sa.getGroup(0).lexicalForm();
          GroupEntry g = internGroup(sp.isEmpty() ? s : sp + s);
          this.igsArray = g.singleArray;
          igJoined = g.ig;
          this.lastGroupDash = g.igDash;
          this.lastGroupId = g.id;
        } else {
          String[] arr = new String[groupCount];
          GroupEntry last = internGroup("");
          for (int i = 0; i < groupCount; i++) {
            String s = sa.getGroup(i).lexicalForm();
            last = internGroup(i == 0 && !sp.isEmpty() ? sp + s : s);
            arr[i] = last.ig;
          }
          this.igsArray = arr;
          igJoined = groupCount == 0 ? "" : String.join("+", arr);
          this.lastGroupDash = last.igDash;
          this.lastGroupId = last.id;
        }
        this.rIg = this.lemma + "+" + igJoined;
        surface = sa.surfaceForm();
        isSpecial = (surface != null && surface.startsWith("<"));
      }

      this.igJoinedId = (this.igsArray.length == 1)
          ? this.lastGroupId
          : assignId(IG_JOINED_IDS, NEXT_GROUP_ID, igJoined);
      this.rIgId = assignId(RIG_IDS, NEXT_RIG_ID, this.rIg);

      this.isProperNoun = (!isSpecial
          && sa.getDictionaryItem() != null
          && sa.getDictionaryItem().secondaryPos == SecondaryPos.ProperNoun);
      this.isVerb = (!isSpecial
          && sa.getDictionaryItem() != null
          && sa.getDictionaryItem().primaryPos == PrimaryPos.Verb);
      this.isNonBeginVerb = (sa != sentenceBegin && this.isVerb);
      this.isEndOrDot = (sa == sentenceEnd || ".".equals(surface));
      this.defaultFirstCharCase = this.isProperNoun ? firstCharCase(surface) : CASE_NONE;

      this.biStateId = (this.rIgId << 2) | (this.isNonBeginVerb ? 2 : 0) | (this.isEndOrDot ? 1 : 0);
    }

    static AnalysisTemplate get(SingleAnalysis sa) {
      if (sa == sentenceBegin) {
        return BEGIN_TEMPLATE;
      }
      if (sa == sentenceEnd) {
        return END_TEMPLATE;
      }
      int slot = (int) ((sa.hashCode() * 0x9E3779B97F4A7C15L) >>> L1_SHIFT) & L1_MASK;
      AnalysisTemplate l1 = L1_CACHE[slot];
      if (l1 != null && (l1.sa == sa || l1.sa.equals(sa))) {
        return l1;
      }
      int slot2 = (slot + 1) & L1_MASK;
      AnalysisTemplate l2 = L1_CACHE[slot2];
      if (l2 != null && (l2.sa == sa || l2.sa.equals(sa))) {
        return l2;
      }
      AnalysisTemplate created = new AnalysisTemplate(sa);
      L1_CACHE[slot2] = l1;
      L1_CACHE[slot] = created;
      return created;
    }
  }

  public static class WordData {
    public final String lemma;
    public final List<String> igs;

    public WordData(String lemma, List<String> igs) {
      this.lemma = lemma;
      this.igs = igs;
    }

    public static WordData fromAnalysis(SingleAnalysis sa) {
      AnalysisTemplate t = AnalysisTemplate.get(sa);
      return new WordData(t.lemma, Arrays.asList(t.igsArray));
    }

    public String lastGroup() {
      if (igs.isEmpty()) {
        return "";
      }
      return igs.get(igs.size() - 1);
    }
  }

  public static class FastFeatureExtractor {
    private final boolean useCache;

    private static final class TrigramKey {
      final SingleAnalysis a1, a2, a3;
      final byte a3Case;
      final int hash;

      TrigramKey(SingleAnalysis a1, SingleAnalysis a2, SingleAnalysis a3, byte a3Case) {
        this.a1 = a1;
        this.a2 = a2;
        this.a3 = a3;
        this.a3Case = a3Case;
        int h = a1.hashCode();
        h = 31 * h + a2.hashCode();
        h = 31 * h + a3.hashCode();
        h = 31 * h + a3Case;
        this.hash = h;
      }

      @Override
      public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        TrigramKey that = (TrigramKey) o;
        return a3Case == that.a3Case
            && a1.equals(that.a1)
            && a2.equals(that.a2)
            && a3.equals(that.a3);
      }

      @Override
      public int hashCode() {
        return hash;
      }
    }

    private final Cache<TrigramKey, IntValueMap<String>> featureCache =
        CacheBuilder.newBuilder()
            .maximumSize(50_000)
            .build();

    public FastFeatureExtractor(boolean useCache) {
      this.useCache = useCache;
    }

    public IntValueMap<String> extractFeatureCounts(List<SingleAnalysis> bestSequence) {
      return extractFeatureCounts(bestSequence, null);
    }

    public IntValueMap<String> extractFeatureCounts(
        List<SingleAnalysis> bestSequence,
        List<WordAnalysis> inputs) {
      if (inputs != null && inputs.size() != bestSequence.size()) {
        throw new IllegalArgumentException(
            "inputs size (" + inputs.size() + ") must match bestSequence size ("
                + bestSequence.size() + ").");
      }
      List<SingleAnalysis> seq = new ArrayList<>(bestSequence.size() + 3);
      seq.add(sentenceBegin);
      seq.add(sentenceBegin);
      seq.addAll(bestSequence);
      seq.add(sentenceEnd);
      IntValueMap<String> featureCounts = new IntValueMap<>();
      for (int i = 2; i < seq.size(); i++) {
        SingleAnalysis[] trigram = {
            seq.get(i - 2),
            seq.get(i - 1),
            seq.get(i)};
        int wordIdx = i - 2;
        String targetSurface =
            (inputs != null && wordIdx < inputs.size()) ? inputs.get(wordIdx).getInput() : null;
        IntValueMap<String> trigramFeatures = extractFromTrigram(trigram, targetSurface);
        for (IntValueMap.Entry<String> s : trigramFeatures.iterableEntries()) {
          featureCounts.incrementByAmount(s.key, s.count);
        }
      }
      return featureCounts;
    }

    public IntValueMap<String> extractFromTrigram(SingleAnalysis[] trigram) {
      return extractFromTrigram(trigram, null);
    }

    public IntValueMap<String> extractFromTrigram(SingleAnalysis[] trigram, String targetSurface) {
      AnalysisTemplate t3 = AnalysisTemplate.get(trigram[2]);
      byte targetCase = t3.isProperNoun
          ? (targetSurface != null
              ? AnalysisTemplate.firstCharCase(targetSurface)
              : t3.defaultFirstCharCase)
          : AnalysisTemplate.CASE_NONE;

      TrigramKey key = null;
      if (useCache) {
        key = new TrigramKey(trigram[0], trigram[1], trigram[2], targetCase);
        IntValueMap<String> cached = featureCache.getIfPresent(key);
        if (cached != null) {
          return cached;
        }
      }

      IntValueMap<String> feats = new IntValueMap<>();
      AnalysisTemplate t1 = AnalysisTemplate.get(trigram[0]);
      AnalysisTemplate t2 = AnalysisTemplate.get(trigram[1]);

      // Baseline Perceptron features
      feats.addOrIncrement("2:" + t1.rIg + "-" + t3.rIg);
      feats.addOrIncrement("3:" + t2.rIg + "-" + t3.rIg);
      feats.addOrIncrement("4:" + t3.rIg);
      feats.addOrIncrement("9:" + t2.lemma + "-" + t3.lemma);
      feats.addOrIncrement("10:" + t3.lemma);
      feats.addOrIncrement("10b:" + t2.lemma);
      feats.addOrIncrement("10c:" + t1.lemma);

      String f15Prefix = "15:" + t1.lastGroupDash + t2.lastGroupDash;
      String f17Prefix = "17:" + t2.lastGroupDash;
      String[] w3Igs = t3.igsArray;
      for (int i = 0; i < w3Igs.length; i++) {
        String ig = w3Igs[i];
        feats.addOrIncrement(f15Prefix + ig);
        feats.addOrIncrement(f17Prefix + ig);
      }

      for (int k = 0; k < w3Igs.length; k++) {
        String p20 = k < AnalysisTemplate.F20_PREFIXES.length
            ? AnalysisTemplate.F20_PREFIXES[k]
            : ("20:" + k + "-");
        feats.addOrIncrement(p20 + w3Igs[k]);
      }
      String f22 = w3Igs.length < AnalysisTemplate.F22_KEYS.length
          ? AnalysisTemplate.F22_KEYS[w3Igs.length]
          : ("22:" + w3Igs.length);
      feats.addOrIncrement(f22);

      // --- Surface & Linguistic Rules (PROPER & ENDSVERB) ---
      if (targetCase == AnalysisTemplate.CASE_UPPER) {
        boolean isSentenceInitial = (trigram[0] == sentenceBegin && trigram[1] == sentenceBegin);
        if (isSentenceInitial) {
          feats.addOrIncrement("P:INIT_PROPER:" + t3.lemma);
        } else {
          feats.addOrIncrement("P:PROPER");
          feats.addOrIncrement("P:PROPER:" + t3.lemma);
        }
      } else if (targetCase == AnalysisTemplate.CASE_LOWER) {
        feats.addOrIncrement("P:LOWER_PROPER");
      }

      if (t3.isEndOrDot && t2.isNonBeginVerb) {
        feats.addOrIncrement("P:ENDSVERB");
      }

      if (useCache && key != null) {
        featureCache.put(key, feats);
      }
      return feats;
    }
  }

  public static class CandidateContext {
    public final SingleAnalysis sa;
    final AnalysisTemplate t;
    public final float uniScore;
    public final float c10bScore;
    public final float c10cScore;
    public final int index;
    final int lastGroupId;
    final int igJoinedId;
    final int rIgId;
    final int biStateId;
    // [CASE_NONE, CASE_UPPER non-init, CASE_LOWER, CASE_UPPER init], null when variant-independent.
    final CandidateContext[] properVariants;

    public CandidateContext(SingleAnalysis sa, WeightLookup model, boolean isSentenceInitial, int index) {
      this(AnalysisTemplate.get(sa), model, isSentenceInitial, index);
    }

    CandidateContext(AnalysisTemplate t, WeightLookup model, boolean isSentenceInitial, int index) {
      this(t, model, isSentenceInitial, t.defaultFirstCharCase, index);
    }

    CandidateContext(
        AnalysisTemplate t,
        WeightLookup model,
        boolean isSentenceInitial,
        byte inputCase,
        int index) {
      this(
          t,
          computeUniScore(t, model, isSentenceInitial, inputCase),
          model.get("10b:", t.lemma),
          model.get("10c:", t.lemma),
          index,
          null);
    }

    private static float computeUniScore(
        AnalysisTemplate t, WeightLookup model, boolean isSentenceInitial, byte inputCase) {
      float base = computeBaseUniScore(t, model);
      if (!t.isProperNoun) {
        return base;
      }
      if (inputCase == AnalysisTemplate.CASE_UPPER) {
        return isSentenceInitial
            ? base + model.get("P:INIT_PROPER:", t.lemma)
            : base + model.get("P:PROPER") + model.get("P:PROPER:", t.lemma);
      }
      return inputCase == AnalysisTemplate.CASE_LOWER ? base + model.get("P:LOWER_PROPER") : base;
    }

    static float computeBaseUniScore(AnalysisTemplate t, WeightLookup model) {
      String[] igs = t.igsArray;
      String f22 = igs.length < AnalysisTemplate.F22_KEYS.length
          ? AnalysisTemplate.F22_KEYS[igs.length]
          : ("22:" + igs.length);
      float base = model.get("4:", t.rIg) + model.get("10:", t.lemma) + model.get(f22);
      for (int k = 0; k < igs.length; k++) {
        String p20 = k < AnalysisTemplate.F20_PREFIXES.length
            ? AnalysisTemplate.F20_PREFIXES[k]
            : ("20:" + k + "-");
        base += model.get(p20, igs[k]);
      }
      return base;
    }

    static CandidateContext createCached(
        AnalysisTemplate t,
        WeightLookup model,
        float properWeight,
        float lowerProperWeight,
        boolean useInputProperCasing) {
      float c10b = model.get("10b:", t.lemma);
      float c10c = model.get("10c:", t.lemma);
      float base = computeBaseUniScore(t, model);
      if (!t.isProperNoun) {
        return new CandidateContext(t, base, c10b, c10c, 0, null);
      }
      if (!useInputProperCasing) {
        float uni = t.defaultFirstCharCase == AnalysisTemplate.CASE_LOWER
            ? base + lowerProperWeight : base;
        return new CandidateContext(t, uni, c10b, c10c, 0, null);
      }
      CandidateContext[] variants = new CandidateContext[]{
          new CandidateContext(t, base, c10b, c10c, 0, null),
          new CandidateContext(
              t, base + properWeight + model.get("P:PROPER:", t.lemma), c10b, c10c, 0, null),
          new CandidateContext(t, base + lowerProperWeight, c10b, c10c, 0, null),
          new CandidateContext(
              t, base + model.get("P:INIT_PROPER:", t.lemma), c10b, c10c, 0, null)
      };
      return new CandidateContext(t, base, c10b, c10c, 0, variants);
    }

    CandidateContext selectVariant(boolean isSentenceInitial, byte inputCase) {
      return properVariants == null
          ? this
          : properVariants[
              inputCase == AnalysisTemplate.CASE_UPPER && isSentenceInitial ? 3 : inputCase];
    }

    private CandidateContext(
        AnalysisTemplate t,
        float uniScore,
        float c10bScore,
        float c10cScore,
        int index,
        CandidateContext[] properVariants) {
      this.sa = t.sa;
      this.t = t;
      this.index = index;
      this.uniScore = uniScore;
      this.c10bScore = c10bScore;
      this.c10cScore = c10cScore;
      this.lastGroupId = t.lastGroupId;
      this.igJoinedId = t.igJoinedId;
      this.rIgId = t.rIgId;
      this.biStateId = t.biStateId;
      this.properVariants = properVariants;
    }
  }

  public static class FastDecoder {
    // Shared across threads: CandidateContext & AnalysisTemplate fields are all final (JLS 17.5 safe publication).
    // 131,072 reference slots (~512 KB total per resolver, shared across all threads), 4-way associative.
    private static final int L1_SCORED_BITS = 17;
    private static final int L1_SCORED_SIZE = 1 << L1_SCORED_BITS;
    private static final int L1_SCORED_MASK = L1_SCORED_SIZE - 4;
    private static final int L1_SCORED_SHIFT = 64 - L1_SCORED_BITS;
    // Bounded pool of 3 MB primitive transition caches for worker/virtual threads (ownerThread uses mainCache with zero CAS).
    private static final int CACHE_POOL_SIZE = 8;
    private static final int CACHE_POOL_MASK = CACHE_POOL_SIZE - 1;
    private static final int TRANSITION_CACHE_BITS = 16;
    private static final int TRANSITION_CACHE_SIZE = 1 << TRANSITION_CACHE_BITS;
    private static final int TRANSITION_CACHE_MASK = TRANSITION_CACHE_SIZE - 1;
    private static final int TRANSITION_HASH_SHIFT = 64 - TRANSITION_CACHE_BITS;

    private static int mixSlot(long key) {
      long z = (key ^ (key >>> 30)) * 0xbf58476d1ce4e5b9L;
      z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
      return (int) (z >>> TRANSITION_HASH_SHIFT);
    }

    static final class DecoderCache {
      final int homeSlot;
      final long[] biKeys = new long[TRANSITION_CACHE_SIZE];
      final float[] biVals = new float[TRANSITION_CACHE_SIZE];
      final long[] f2Keys = new long[TRANSITION_CACHE_SIZE];
      final float[] f2Vals = new float[TRANSITION_CACHE_SIZE];
      final long[] f15Keys = new long[TRANSITION_CACHE_SIZE];
      final float[] f15Vals = new float[TRANSITION_CACHE_SIZE];
      final long[] f17Keys = new long[TRANSITION_CACHE_SIZE];
      final float[] f17Vals = new float[TRANSITION_CACHE_SIZE];

      DecoderCache(int homeSlot) {
        this.homeSlot = homeSlot;
      }
    }

    public final WeightLookup model;
    public final FastFeatureExtractor extractor;
    private final boolean immutableModel;
    private final boolean useInputProperCasing;
    private final float properWeight;
    private final float lowerProperWeight;
    private final float endsVerbWeight;
    private final Thread ownerThread;
    private final DecoderCache mainCache;
    private final CandidateContext[] l1Scored;
    private final AtomicReferenceArray<DecoderCache> cachePool;
    private final AtomicInteger allocatedCaches;
    private final CandidateContext beginContext;
    private final CandidateContext endContext;
    private final CandidateContext[] beginCandidates;
    private DecodeMode mode = DEFAULT_MODE;
    private int beamSize = -1;

    public FastDecoder(WeightLookup model, FastFeatureExtractor extractor) {
      this.model = Objects.requireNonNull(model, "model cannot be null");
      this.extractor = extractor != null ? extractor : new FastFeatureExtractor(false);
      this.immutableModel = (model instanceof CompressedWeights);
      if (this.immutableModel) {
        this.properWeight = model.get("P:PROPER");
        this.lowerProperWeight = model.get("P:LOWER_PROPER");
        // Legacy compressed models (e.g. model_15k_v25.bin) were trained with lowercased
        // surfaceForm(), leaving P:PROPER at 0 and folding the proper-noun prior into P:LOWER_PROPER.
        this.useInputProperCasing = (this.properWeight != 0f || this.lowerProperWeight == 0f);
        this.endsVerbWeight = model.get("P:ENDSVERB");
        this.ownerThread = Thread.currentThread();
        this.mainCache = new DecoderCache(-1);
        this.l1Scored = new CandidateContext[L1_SCORED_SIZE];
        this.cachePool = new AtomicReferenceArray<>(CACHE_POOL_SIZE);
        this.allocatedCaches = new AtomicInteger(0);
      } else {
        this.properWeight = 0f;
        this.lowerProperWeight = 0f;
        this.useInputProperCasing = true;
        this.endsVerbWeight = 0f;
        this.ownerThread = null;
        this.mainCache = null;
        this.l1Scored = null;
        this.cachePool = null;
        this.allocatedCaches = null;
      }
      this.beginContext = new CandidateContext(AnalysisTemplate.BEGIN_TEMPLATE, model, false, 0);
      this.endContext = new CandidateContext(AnalysisTemplate.END_TEMPLATE, model, false, 0);
      this.beginCandidates = new CandidateContext[]{this.beginContext};
    }

    public FastDecoder(WeightLookup model) {
      this(model, new FastFeatureExtractor(false));
    }

    private DecoderCache acquireCache() {
      if (!immutableModel) {
        return null;
      }
      Thread current = Thread.currentThread();
      if (current == ownerThread) {
        return mainCache;
      }
      int pref = ((int) current.threadId()) & CACHE_POOL_MASK;
      DecoderCache c = cachePool.getAndSet(pref, null);
      if (c != null) {
        return c;
      }
      for (int i = 1; i < CACHE_POOL_SIZE; i++) {
        c = cachePool.getAndSet((pref + i) & CACHE_POOL_MASK, null);
        if (c != null) {
          return c;
        }
      }
      if (allocatedCaches.get() < CACHE_POOL_SIZE - 1
          && allocatedCaches.getAndIncrement() < CACHE_POOL_SIZE - 1) {
        return new DecoderCache(pref);
      }
      return null;
    }

    private void releaseCache(DecoderCache c) {
      if (c == null || c == mainCache) {
        return;
      }
      if (cachePool.compareAndSet(c.homeSlot, null, c)) {
        return;
      }
      for (int i = 1; i < CACHE_POOL_SIZE; i++) {
        if (cachePool.compareAndSet((c.homeSlot + i) & CACHE_POOL_MASK, null, c)) {
          return;
        }
      }
    }

    private CandidateContext getCandidateContext(
        SingleAnalysis sa,
        boolean isSentenceInitial,
        byte inputCase,
        int index) {
      CandidateContext[] table = this.l1Scored;
      if (table != null) {
        int base = (int) ((sa.hashCode() * 0x9E3779B97F4A7C15L) >>> L1_SCORED_SHIFT) & L1_SCORED_MASK;
        CandidateContext sc0 = table[base];
        if (sc0 != null && (sc0.sa == sa || sc0.sa.equals(sa))) {
          return sc0.selectVariant(isSentenceInitial, inputCase);
        }
        CandidateContext sc1 = table[base + 1];
        if (sc1 != null && (sc1.sa == sa || sc1.sa.equals(sa))) {
          return sc1.selectVariant(isSentenceInitial, inputCase);
        }
        CandidateContext sc2 = table[base + 2];
        if (sc2 != null && (sc2.sa == sa || sc2.sa.equals(sa))) {
          table[base + 2] = sc0;
          table[base] = sc2;
          return sc2.selectVariant(isSentenceInitial, inputCase);
        }
        CandidateContext sc3 = table[base + 3];
        if (sc3 != null && (sc3.sa == sa || sc3.sa.equals(sa))) {
          table[base + 3] = sc1;
          table[base + 1] = sc0;
          table[base] = sc3;
          return sc3.selectVariant(isSentenceInitial, inputCase);
        }
        CandidateContext loaded = CandidateContext.createCached(
            AnalysisTemplate.get(sa), model, properWeight, lowerProperWeight, useInputProperCasing);
        table[base + 3] = sc2;
        table[base + 2] = sc1;
        table[base + 1] = sc0;
        table[base] = loaded;
        return loaded.selectVariant(isSentenceInitial, inputCase);
      }
      return new CandidateContext(AnalysisTemplate.get(sa), model, isSentenceInitial, inputCase, index);
    }

    private float getEndsVerbWeight() {
      return immutableModel ? endsVerbWeight : model.get("P:ENDSVERB");
    }

    float getCachedF17(DecoderCache cache, CandidateContext w2, CandidateContext w3) {
      if (cache == null || ((w2.lastGroupId | w3.igJoinedId) & AnalysisTemplate.OVERFLOW_ID_BIT) != 0) {
        float s17 = 0f;
        String w2LastDash = w2.t.lastGroupDash;
        String[] w3Igs = w3.t.igsArray;
        for (int i = 0; i < w3Igs.length; i++) {
          s17 += model.get("17:", w2LastDash, w3Igs[i]);
        }
        return s17;
      }
      long key = (((long) w2.lastGroupId) << 32) | (w3.igJoinedId & 0xFFFFFFFFL);
      long[] keys = cache.f17Keys;
      float[] vals = cache.f17Vals;
      int slot = mixSlot(key);
      if (keys[slot] == key) {
        return vals[slot];
      }
      int slot2 = (slot + 1) & TRANSITION_CACHE_MASK;
      if (keys[slot2] == key) {
        return vals[slot2];
      }
      float s17 = 0f;
      String w2LastDash = w2.t.lastGroupDash;
      String[] w3Igs = w3.t.igsArray;
      for (int i = 0; i < w3Igs.length; i++) {
        s17 += model.get("17:", w2LastDash, w3Igs[i]);
      }
      keys[slot2] = keys[slot];
      vals[slot2] = vals[slot];
      keys[slot] = key;
      vals[slot] = s17;
      return s17;
    }

    float getCachedBigram(DecoderCache cache, CandidateContext w2, CandidateContext w3) {
      if (cache == null || ((w2.rIgId | w3.rIgId) & AnalysisTemplate.OVERFLOW_ID_BIT) != 0) {
        return computeBigramScore(w2, w3);
      }
      long key = (((long) w2.biStateId) << 32) | (w3.biStateId & 0xFFFFFFFFL);
      long[] keys = cache.biKeys;
      float[] vals = cache.biVals;
      int slot = mixSlot(key);
      if (keys[slot] == key) {
        return vals[slot];
      }
      int slot2 = (slot + 1) & TRANSITION_CACHE_MASK;
      if (keys[slot2] == key) {
        return vals[slot2];
      }
      float score = model.get("3:", w2.t.rIg, "-", w3.t.rIg)
          + model.get("9:", w2.t.lemma, "-", w3.t.lemma)
          + w2.c10bScore
          + getCachedF17(cache, w2, w3);
      if (w3.t.isEndOrDot && w2.t.isNonBeginVerb) {
        score += endsVerbWeight;
      }
      keys[slot2] = keys[slot];
      vals[slot2] = vals[slot];
      keys[slot] = key;
      vals[slot] = score;
      return score;
    }

    float getCachedF2(DecoderCache cache, CandidateContext w1, CandidateContext w3) {
      if (cache == null || ((w1.rIgId | w3.rIgId) & AnalysisTemplate.OVERFLOW_ID_BIT) != 0) {
        return model.get("2:", w1.t.rIg, "-", w3.t.rIg) + w1.c10cScore;
      }
      long key = (((long) w1.rIgId) << 32) | (w3.rIgId & 0xFFFFFFFFL);
      long[] keys = cache.f2Keys;
      float[] vals = cache.f2Vals;
      int slot = mixSlot(key);
      if (keys[slot] == key) {
        return vals[slot];
      }
      int slot2 = (slot + 1) & TRANSITION_CACHE_MASK;
      if (keys[slot2] == key) {
        return vals[slot2];
      }
      float score = model.get("2:", w1.t.rIg, "-", w3.t.rIg) + w1.c10cScore;
      keys[slot2] = keys[slot];
      vals[slot2] = vals[slot];
      keys[slot] = key;
      vals[slot] = score;
      return score;
    }

    float getCachedF15(
        DecoderCache cache,
        CandidateContext w1,
        CandidateContext w2,
        CandidateContext w3) {
      if (cache == null || ((w1.lastGroupId | w2.lastGroupId | w3.igJoinedId) >>> 20) != 0) {
        float score = 0f;
        String d1 = w1.t.lastGroupDash;
        String d2 = w2.t.lastGroupDash;
        String[] igs = w3.t.igsArray;
        for (int i = 0; i < igs.length; i++) {
          score += model.get("15:", d1, d2, igs[i]);
        }
        return score;
      }
      long key = (((long) w1.lastGroupId) << 42)
          | (((long) w2.lastGroupId) << 21)
          | (w3.igJoinedId & 0x1FFFFFL);
      long[] keys = cache.f15Keys;
      float[] vals = cache.f15Vals;
      int slot = mixSlot(key);
      if (keys[slot] == key) {
        return vals[slot];
      }
      int slot2 = (slot + 1) & TRANSITION_CACHE_MASK;
      if (keys[slot2] == key) {
        return vals[slot2];
      }
      float score = 0f;
      String d1 = w1.t.lastGroupDash;
      String d2 = w2.t.lastGroupDash;
      String[] igs = w3.t.igsArray;
      for (int i = 0; i < igs.length; i++) {
        score += model.get("15:", d1, d2, igs[i]);
      }
      keys[slot2] = keys[slot];
      vals[slot2] = vals[slot];
      keys[slot] = key;
      vals[slot] = score;
      return score;
    }

    public DecodeMode getDecodeMode() {
      return this.mode;
    }

    public void setDecodeMode(DecodeMode mode) {
      if (mode == null) {
        throw new IllegalArgumentException("DecodeMode cannot be null");
      }
      this.mode = mode;
      if (mode == DecodeMode.VITERBI) {
        this.beamSize = -1;
      } else if (mode == DecodeMode.BEAM) {
        if (this.beamSize <= 0) {
          this.beamSize = DEFAULT_BEAM_SIZE;
        }
      }
    }

    public boolean isExactViterbi() {
      return this.mode == DecodeMode.VITERBI;
    }

    public void setExactViterbi() {
      setDecodeMode(DecodeMode.VITERBI);
    }

    public void setBeamSize(int beamSize) {
      if (beamSize <= 0) {
        setDecodeMode(DecodeMode.VITERBI);
      } else {
        this.mode = DecodeMode.BEAM;
        this.beamSize = beamSize;
      }
    }

    public int getBeamSize() {
      return this.beamSize;
    }

    public void setGreedy(boolean greedy) {
      if (greedy) {
        setDecodeMode(DecodeMode.GREEDY);
      } else {
        setDecodeMode(DecodeMode.VITERBI);
      }
    }

    public boolean isGreedy() {
      return this.mode == DecodeMode.GREEDY;
    }

    public float computeBigramScore(CandidateContext w2, CandidateContext w3) {
      float score = model.get("3:", w2.t.rIg, "-", w3.t.rIg)
          + model.get("9:", w2.t.lemma, "-", w3.t.lemma)
          + w2.c10bScore;
      String w2LastDash = w2.t.lastGroupDash;
      String[] w3Igs = w3.t.igsArray;
      for (int i = 0; i < w3Igs.length; i++) {
        score += model.get("17:", w2LastDash, w3Igs[i]);
      }

      if (w3.t.isEndOrDot && w2.t.isNonBeginVerb) {
        score += getEndsVerbWeight();
      }
      return score;
    }

    public float computeTrigramScore(CandidateContext w1, CandidateContext w2, CandidateContext w3) {
      float score = model.get("2:", w1.t.rIg, "-", w3.t.rIg) + w1.c10cScore;
      String d1 = w1.t.lastGroupDash;
      String d2 = w2.t.lastGroupDash;
      String[] w3Igs = w3.t.igsArray;
      for (int i = 0; i < w3Igs.length; i++) {
        score += model.get("15:", d1, d2, w3Igs[i]);
      }
      return score;
    }

    public float computeTrigramScore(FastHypothesis h, CandidateContext w3, float f2Score) {
      float score = f2Score;
      String d1 = h.prevCtx.t.lastGroupDash;
      String d2 = h.currCtx.t.lastGroupDash;
      String[] w3Igs = w3.t.igsArray;
      for (int i = 0; i < w3Igs.length; i++) {
        score += model.get("15:", d1, d2, w3Igs[i]);
      }
      return score;
    }

    public float computeTrigramScore(FastHypothesis h, CandidateContext w3) {
      float f2 = model.get("2:", h.prevCtx.t.rIg, "-", w3.t.rIg) + h.prevCtx.c10cScore;
      return computeTrigramScore(h, w3, f2);
    }

    public FastDecodeResult bestPath(List<WordAnalysis> sentence) {
      int sentenceSize = sentence.size();
      if (sentenceSize == 0) {
        throw new IllegalArgumentException("bestPath cannot be called with empty sentence.");
      }

      final DecoderCache cache = acquireCache();
      try {
        FastHypothesis[] currentList = new FastHypothesis[]{
            new FastHypothesis(beginContext, beginContext, null, 0f)
        };
        int currentSize = 1;

        CandidateContext[] prevPrevCandidates = beginCandidates;
        CandidateContext[] prevCandidates = beginCandidates;
        boolean isBeam = (mode == DecodeMode.BEAM && beamSize > 0);

        for (int wordIdx = 0; wordIdx < sentenceSize; wordIdx++) {
          WordAnalysis analysisData = sentence.get(wordIdx);
          List<SingleAnalysis> analyses = analysisData.getAnalysisResults();
          int K = analyses.size();
          boolean isSentenceInitial = (wordIdx == 0);
          byte inputCase = useInputProperCasing
              ? AnalysisTemplate.firstCharCase(analysisData.getInput())
              : AnalysisTemplate.CASE_NONE;
          CandidateContext[] candidates;
          if (K == 0) {
            K = 1;
            candidates = new CandidateContext[]{
                getCandidateContext(
                    SingleAnalysis.unknown(analysisData.getInput()), isSentenceInitial, inputCase, 0)
            };
          } else {
            candidates = new CandidateContext[K];
            for (int i = 0; i < K; i++) {
              candidates[i] = getCandidateContext(analyses.get(i), isSentenceInitial, inputCase, i);
            }
          }

        // Fast path when there is only 1 active parent hypothesis (always true at wordIdx == 0
        // and immediately after any pair of unambiguous tokens)
        if (currentSize == 1) {
          FastHypothesis h = currentList[0];
          CandidateContext w1 = h.prevCtx;
          CandidateContext w2 = h.currCtx;
          int w2Idx = h.currIdx;
          if (K == 1) {
            CandidateContext cand = candidates[0];
            float totalScore = h.score
                + cand.uniScore
                + getCachedBigram(cache, w2, cand)
                + getCachedF2(cache, w1, cand)
                + getCachedF15(cache, w1, w2, cand);
            currentList = new FastHypothesis[]{new FastHypothesis(w2, cand, h, totalScore, w2Idx, 0)};
            currentSize = 1;
          } else {
            FastHypothesis[] nextList = new FastHypothesis[K];
            float hScore = h.score;
            for (int k = 0; k < K; k++) {
              CandidateContext cand = candidates[k];
              float totalScore = hScore
                  + cand.uniScore
                  + getCachedBigram(cache, w2, cand)
                  + getCachedF2(cache, w1, cand)
                  + getCachedF15(cache, w1, w2, cand);
              nextList[k] = new FastHypothesis(w2, cand, h, totalScore, w2Idx, k);
            }

            if (isBeam && K > beamSize) {
              Arrays.sort(nextList, (a, b) -> Float.compare(b.score, a.score));
              currentList = Arrays.copyOf(nextList, beamSize);
              currentSize = beamSize;
            } else {
              currentList = nextList;
              currentSize = K;
            }
          }
          prevPrevCandidates = prevCandidates;
          prevCandidates = candidates;
          continue;
        }

        int PP = prevPrevCandidates.length;
        int P = prevCandidates.length;

        if (P == 1 && K == 1) {
          CandidateContext w2 = prevCandidates[0];
          CandidateContext cand = candidates[0];
          float baseScore = cand.uniScore + getCachedBigram(cache, w2, cand);
          FastHypothesis bestParent = null;
          float bestScore = -Float.MAX_VALUE;
          for (int hIdx = 0; hIdx < currentSize; hIdx++) {
            FastHypothesis h = currentList[hIdx];
            CandidateContext w1 = h.prevCtx;
            float s = h.score
                + baseScore
                + getCachedF2(cache, w1, cand)
                + getCachedF15(cache, w1, w2, cand);
            if (s > bestScore) {
              bestScore = s;
              bestParent = h;
            }
          }
          currentList = new FastHypothesis[]{new FastHypothesis(w2, cand, bestParent, bestScore, 0, 0)};
          currentSize = 1;
          prevPrevCandidates = prevCandidates;
          prevCandidates = candidates;
          continue;
        }

        // Precompute bigram scores for all (prevCandidate, candidate) pairs with state ID deduplication
        float[][] biScores = new float[P][];
        for (int j = 0; j < P; j++) {
          CandidateContext p = prevCandidates[j];
          int pBiId = p.biStateId;
          int sameJ = -1;
          if ((p.rIgId & AnalysisTemplate.OVERFLOW_ID_BIT) == 0) {
            for (int j0 = 0; j0 < j; j0++) {
              if (prevCandidates[j0].biStateId == pBiId) {
                sameJ = j0;
                break;
              }
            }
          }
          if (sameJ >= 0) {
            biScores[j] = biScores[sameJ];
            continue;
          }

          float[] biRow = new float[K];
          for (int k = 0; k < K; k++) {
            CandidateContext cand = candidates[k];
            int cBiId = cand.biStateId;
            int sameK = -1;
            if ((cand.rIgId & AnalysisTemplate.OVERFLOW_ID_BIT) == 0) {
              for (int k0 = 0; k0 < k; k0++) {
                if (candidates[k0].biStateId == cBiId) {
                  sameK = k0;
                  break;
                }
              }
            }
            biRow[k] = (sameK >= 0) ? biRow[sameK] : getCachedBigram(cache, p, cand);
          }
          biScores[j] = biRow;
        }

        // Precompute Feature 2 scores for all (prevPrevCandidate, candidate) pairs with rIgId deduplication
        float[][] f2Scores = new float[PP][];
        for (int pp = 0; pp < PP; pp++) {
          CandidateContext prevPrev = prevPrevCandidates[pp];
          int ppRigId = prevPrev.rIgId;
          int samePp = -1;
          if ((ppRigId & AnalysisTemplate.OVERFLOW_ID_BIT) == 0) {
            for (int pp0 = 0; pp0 < pp; pp0++) {
              if (prevPrevCandidates[pp0].rIgId == ppRigId) {
                samePp = pp0;
                break;
              }
            }
          }
          if (samePp >= 0) {
            f2Scores[pp] = f2Scores[samePp];
            continue;
          }
          float[] row = new float[K];
          for (int k = 0; k < K; k++) {
            CandidateContext cand = candidates[k];
            int cRigId = cand.rIgId;
            int sameK = -1;
            if ((cRigId & AnalysisTemplate.OVERFLOW_ID_BIT) == 0) {
              for (int k0 = 0; k0 < k; k0++) {
                if (candidates[k0].rIgId == cRigId) {
                  sameK = k0;
                  break;
                }
              }
            }
            row[k] = (sameK >= 0) ? row[sameK] : getCachedF2(cache, prevPrev, cand);
          }
          f2Scores[pp] = row;
        }

        // 2nd-order Markov grid recombination: state is (candidate at t-1, candidate at t)
        int pk = P * K;
        float[] bestScoreGrid = new float[pk];
        FastHypothesis[] bestParentGrid = new FastHypothesis[pk];
        Arrays.fill(bestScoreGrid, -Float.MAX_VALUE);

        for (int hIdx = 0; hIdx < currentSize; hIdx++) {
          FastHypothesis h = currentList[hIdx];
          int prevIdx = h.currIdx;
          int ppIdx = h.prevIdx;
          float hScore = h.score;
          CandidateContext w1 = h.prevCtx;
          CandidateContext w2 = h.currCtx;
          float[] biRow = biScores[prevIdx];
          float[] f2Row = f2Scores[ppIdx];
          int gridOff = prevIdx * K;

          for (int k = 0; k < K; k++) {
            CandidateContext cand = candidates[k];
            float totalScore = hScore + cand.uniScore + biRow[k] + f2Row[k]
                + getCachedF15(cache, w1, w2, cand);
            int idx = gridOff + k;
            if (totalScore > bestScoreGrid[idx]) {
              bestScoreGrid[idx] = totalScore;
              bestParentGrid[idx] = h;
            }
          }
        }

        FastHypothesis[] nextList = new FastHypothesis[pk];
        int nextSize = 0;
        for (int j = 0; j < P; j++) {
          int gridOff = j * K;
          for (int k = 0; k < K; k++) {
            int idx = gridOff + k;
            FastHypothesis parent = bestParentGrid[idx];
            if (parent != null) {
              nextList[nextSize++] =
                  new FastHypothesis(parent.currCtx, candidates[k], parent, bestScoreGrid[idx], j, k);
            }
          }
        }

        if (isBeam && nextSize > beamSize) {
          Arrays.sort(nextList, 0, nextSize, (a, b) -> Float.compare(b.score, a.score));
          currentList = Arrays.copyOf(nextList, beamSize);
          currentSize = beamSize;
        } else {
          currentList = nextList;
          currentSize = nextSize;
        }

        prevPrevCandidates = prevCandidates;
        prevCandidates = candidates;
      }

      // Sentence end scoring
      int PP = prevPrevCandidates.length;
      int P = prevCandidates.length;
      float endUni = endContext.uniScore;

      FastHypothesis best = null;
      if (currentSize == 1) {
        FastHypothesis h = currentList[0];
        h.score += endUni
            + getCachedBigram(cache, h.currCtx, endContext)
            + getCachedF2(cache, h.prevCtx, endContext)
            + getCachedF15(cache, h.prevCtx, h.currCtx, endContext);
        best = h;
      } else {
        float[] endBiScores = new float[P];
        for (int j = 0; j < P; j++) {
          CandidateContext p = prevCandidates[j];
          int pBiId = p.biStateId;
          int sameJ = -1;
          if ((p.rIgId & AnalysisTemplate.OVERFLOW_ID_BIT) == 0) {
            for (int j0 = 0; j0 < j; j0++) {
              if (prevCandidates[j0].biStateId == pBiId) {
                sameJ = j0;
                break;
              }
            }
          }
          endBiScores[j] = (sameJ >= 0) ? endBiScores[sameJ] : getCachedBigram(cache, p, endContext);
        }

        float[] endF2Scores = new float[PP];
        for (int pp = 0; pp < PP; pp++) {
          CandidateContext prevPrev = prevPrevCandidates[pp];
          int ppRigId = prevPrev.rIgId;
          int samePp = -1;
          if ((ppRigId & AnalysisTemplate.OVERFLOW_ID_BIT) == 0) {
            for (int pp0 = 0; pp0 < pp; pp0++) {
              if (prevPrevCandidates[pp0].rIgId == ppRigId) {
                samePp = pp0;
                break;
              }
            }
          }
          endF2Scores[pp] = (samePp >= 0) ? endF2Scores[samePp] : getCachedF2(cache, prevPrev, endContext);
        }

        for (int hIdx = 0; hIdx < currentSize; hIdx++) {
          FastHypothesis h = currentList[hIdx];
          h.score += endUni
              + endBiScores[h.currIdx]
              + endF2Scores[h.prevIdx]
              + getCachedF15(cache, h.prevCtx, h.currCtx, endContext);
          if (best == null || h.score > best.score) {
            best = h;
          }
        }
      }

      float bestScore = (best != null) ? best.score : 0;
      SingleAnalysis[] parsed = new SingleAnalysis[sentenceSize];
      int pos = sentenceSize - 1;
      while (best != null && best.previous != null && pos >= 0) {
        parsed[pos--] = best.current;
        best = best.previous;
      }

      return new FastDecodeResult(Arrays.asList(parsed), bestScore);
      } finally {
        releaseCache(cache);
      }
    }

    public FastDecodeResult bestPathGreedy(List<WordAnalysis> sentence) {
      if (sentence.isEmpty()) {
        throw new IllegalArgumentException("bestPath cannot be called with empty sentence.");
      }

      final DecoderCache cache = acquireCache();
      try {
        CandidateContext prevPrev = beginContext;
        CandidateContext prev = beginContext;
        float totalScore = 0;
        List<SingleAnalysis> result = new ArrayList<>(sentence.size());

        for (int wordIdx = 0; wordIdx < sentence.size(); wordIdx++) {
          WordAnalysis analysisData = sentence.get(wordIdx);
          List<SingleAnalysis> analyses = analysisData.getAnalysisResults();
          if (analyses.isEmpty()) {
            analyses = Collections.singletonList(SingleAnalysis.unknown(analysisData.getInput()));
          }

          boolean isSentenceInitial = (wordIdx == 0);
          byte inputCase = useInputProperCasing
              ? AnalysisTemplate.firstCharCase(analysisData.getInput())
              : AnalysisTemplate.CASE_NONE;
          CandidateContext bestCandidate = null;
          float bestStepScore = -Float.MAX_VALUE;

          for (int i = 0; i < analyses.size(); i++) {
            SingleAnalysis sa = analyses.get(i);
            CandidateContext cand = getCandidateContext(sa, isSentenceInitial, inputCase, i);
            float stepScore = cand.uniScore
                + getCachedBigram(cache, prev, cand)
                + getCachedF2(cache, prevPrev, cand)
                + getCachedF15(cache, prevPrev, prev, cand);
            if (stepScore > bestStepScore || bestCandidate == null) {
              bestStepScore = stepScore;
              bestCandidate = cand;
            }
          }

          totalScore += bestStepScore;
          result.add(bestCandidate.sa);
          prevPrev = prev;
          prev = bestCandidate;
        }

        // Sentence end scoring
        float endStepScore = endContext.uniScore
            + getCachedBigram(cache, prev, endContext)
            + getCachedF2(cache, prevPrev, endContext)
            + getCachedF15(cache, prevPrev, prev, endContext);
        totalScore += endStepScore;

        return new FastDecodeResult(result, totalScore);
      } finally {
        releaseCache(cache);
      }
    }
  }

  public static class FastDecodeResult {
    public final List<SingleAnalysis> bestParse;
    public final float score;

    public FastDecodeResult(List<SingleAnalysis> bestParse, float score) {
      this.bestParse = bestParse;
      this.score = score;
    }
  }

  public static class FastHypothesis implements Scorable {
    public final SingleAnalysis prev;
    public final SingleAnalysis current;
    public final CandidateContext prevCtx;
    public final CandidateContext currCtx;
    public final FastHypothesis previous;
    final int prevIdx;
    final int currIdx;
    public float score;
    private int hash;

    public FastHypothesis(
        CandidateContext prevCtx,
        CandidateContext currCtx,
        FastHypothesis previous,
        float score) {
      this(prevCtx, currCtx, previous, score, prevCtx.index, currCtx.index);
    }

    FastHypothesis(
        CandidateContext prevCtx,
        CandidateContext currCtx,
        FastHypothesis previous,
        float score,
        int prevIdx,
        int currIdx) {
      this.prevCtx = prevCtx;
      this.currCtx = currCtx;
      this.prev = prevCtx.sa;
      this.current = currCtx.sa;
      this.previous = previous;
      this.score = score;
      this.prevIdx = prevIdx;
      this.currIdx = currIdx;
    }

    public String getF15Prefix() {
      return "15:" + prevCtx.t.lastGroupDash + currCtx.t.lastGroupDash;
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) return true;
      if (o == null || getClass() != o.getClass()) return false;
      FastHypothesis that = (FastHypothesis) o;
      return prev.equals(that.prev) && current.equals(that.current);
    }

    @Override
    public int hashCode() {
      int h = this.hash;
      if (h == 0) {
        h = 31 * this.prev.hashCode() + this.current.hashCode();
        this.hash = h;
      }
      return h;
    }

    @Override
    public float getScore() {
      return score;
    }
  }
}
