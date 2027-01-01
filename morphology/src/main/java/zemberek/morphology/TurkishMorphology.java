package zemberek.morphology;

import com.google.common.base.Stopwatch;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import zemberek.core.logging.Log;
import zemberek.core.text.TextUtil;
import zemberek.core.turkish.PrimaryPos;
import zemberek.core.turkish.RootAttribute;
import zemberek.core.turkish.SecondaryPos;
import zemberek.core.turkish.StemAndEnding;
import zemberek.core.turkish.Turkish;
import zemberek.core.turkish.TurkishAlphabet;
import zemberek.morphology.ambiguity.AmbiguityResolver;
import zemberek.morphology.ambiguity.fast.FastPerceptronAmbiguityResolver;
import zemberek.morphology.analysis.AnalysisCache;
import zemberek.morphology.analysis.RuleBasedAnalyzer;
import zemberek.morphology.analysis.SentenceAnalysis;
import zemberek.morphology.analysis.SingleAnalysis;
import zemberek.morphology.analysis.UnidentifiedTokenAnalyzer;
import zemberek.morphology.analysis.WordAnalysis;
import zemberek.morphology.analysis.mwe.MultiWordExpressionAnalyzer;
import zemberek.morphology.analysis.mwe.MultiWordExpressionLexicon;
import zemberek.morphology.analysis.mwe.MweConfig;
import zemberek.morphology.analysis.mwe.MweMode;
import zemberek.morphology.generator.WordGenerator;
import zemberek.morphology.lexicon.RootLexicon;
import zemberek.morphology.morphotactics.InformalTurkishMorphotactics;
import zemberek.morphology.morphotactics.TurkishMorphotactics;
import zemberek.tokenization.TurkishTokenizer;
import zemberek.tokenization.Token;

// TODO: mothods require some re-thinking.
// analysis method should probably not apply unidentified token analysis.
// this should be left to the user.
public class TurkishMorphology {

  private RootLexicon lexicon;
  private RuleBasedAnalyzer analyzer;
  private WordGenerator wordGenerator;
  private UnidentifiedTokenAnalyzer unidentifiedTokenAnalyzer;
  private TurkishTokenizer tokenizer;
  private AnalysisCache cache;
  private TurkishMorphotactics morphotactics;
  private volatile AmbiguityResolver ambiguityResolver;
  private MultiWordExpressionAnalyzer mweAnalyzer;
  private MweMode mweMode = MweMode.SPAN;

  private boolean useUnidentifiedTokenAnalyzer;
  private boolean useCache;
  private boolean ignoreDiacriticsInAnalysis;

  private TurkishMorphology(Builder builder) {

    if (builder.morphotactics != null) {
      if (builder.informalAnalysis
          && !(builder.morphotactics instanceof InformalTurkishMorphotactics)) {
        throw new IllegalArgumentException(
            "useInformalAnalysis() requires an InformalTurkishMorphotactics instance when "
                + "setMorphotactics() is used.");
      }
      this.lexicon = Objects.requireNonNull(
          builder.morphotactics.getRootLexicon(),
          "morphotactics root lexicon cannot be null");
    } else {
      this.lexicon = builder.lexicon;
    }
    if (lexicon.isEmpty()) {
      Log.warn("TurkishMorphology class is being instantiated with empty root lexicon.");
    }

    this.morphotactics = builder.morphotactics != null
        ? builder.morphotactics
        : (builder.informalAnalysis
            ? new InformalTurkishMorphotactics(this.lexicon)
            : new TurkishMorphotactics(this.lexicon));

    this.ignoreDiacriticsInAnalysis = builder.ignoreDiacriticsInAnalysis;
    this.analyzer = builder.ignoreDiacriticsInAnalysis ?
        RuleBasedAnalyzer.ignoreDiacriticsInstance(morphotactics) :
        RuleBasedAnalyzer.instance(morphotactics);

    this.wordGenerator = new WordGenerator(morphotactics);
    this.unidentifiedTokenAnalyzer = new UnidentifiedTokenAnalyzer(analyzer);
    this.tokenizer = builder.tokenizer;

    if (builder.useDynamicCache) {
      if (builder.cache == null) {
        cache = new AnalysisCache.Builder().build();
      } else {
        cache = builder.cache;
      }
    }
    this.useCache = builder.useDynamicCache;
    this.useUnidentifiedTokenAnalyzer = builder.useUnidentifiedTokenAnalyzer;

    this.ambiguityResolver = builder.ambiguityResolver;
    initMultiWordExpressions(builder.mweConfig);
  }

  /** Initializes optional Multi-Word Expression (MWE) analyzers when {@code mweConfig} is enabled. */
  private void initMultiWordExpressions(MweConfig mweConfig) {
    if (mweConfig == null) {
      return;
    }
    this.mweMode = mweConfig.mode();
    MultiWordExpressionLexicon mweLex = mweConfig.mweLexicon() != null
        ? mweConfig.mweLexicon()
        : MultiWordExpressionLexicon.getDefault();
    this.mweAnalyzer = new MultiWordExpressionAnalyzer(
        mweLex,
        this.morphotactics,
        this.analyzer,
        this.ignoreDiacriticsInAnalysis,
        mweConfig.enableProductiveMReduplication());
  }

  public MultiWordExpressionAnalyzer getMweAnalyzer() {
    return mweAnalyzer;
  }

  public MweMode getMweMode() {
    return mweMode;
  }

  public AmbiguityResolver getAmbiguityResolver() {
    AmbiguityResolver resolver = this.ambiguityResolver;
    if (resolver == null) {
      synchronized (this) {
        resolver = this.ambiguityResolver;
        if (resolver == null) {
          this.ambiguityResolver = resolver = FastPerceptronAmbiguityResolver.createDefault();
        }
      }
    }
    return resolver;
  }

  public RuleBasedAnalyzer getAnalyzer() {
    return analyzer;
  }

  public UnidentifiedTokenAnalyzer getUnidentifiedTokenAnalyzer() {
    return unidentifiedTokenAnalyzer;
  }

  public static TurkishMorphology createWithDefaults() {
    Stopwatch sw = Stopwatch.createStarted();
    TurkishMorphology instance = new Builder().setLexicon(RootLexicon.getDefault()).build();
    Log.info("Initialized in %d ms.", sw.elapsed(TimeUnit.MILLISECONDS));
    return instance;
  }

  public static TurkishMorphology create(RootLexicon lexicon) {
    return new Builder().setLexicon(lexicon).build();
  }

  public TurkishMorphotactics getMorphotactics() {
    return morphotactics;
  }

  public WordAnalysis analyze(String word) {
    return useCache ? analyzeWithCache(word) : analyzeWithoutCache(word);
  }

  public WordAnalysis analyze(Token token) {
    return useCache ? cache.getAnalysis(token, this::analyzeWithoutCache) : analyzeWithoutCache(token);
  }

  private WordAnalysis analyzeWithCache(String word) {
    return cache.getAnalysis(word, this::analyzeWithoutCache);
  }

  public void invalidateCache() {
    if (useCache) {
      cache.invalidateDynamicCache();
    }
  }

  public RootLexicon getLexicon() {
    return lexicon;
  }

  /**
   * Normalizes the input word and analyses it. If word cannot be parsed following occurs: - if
   * input is a number, system tries to parse it by creating a number DictionaryEntry. - if input
   * starts with a capital letter, or contains ['] adds a Dictionary entry as a proper noun. - if
   * above options does not generate a result, it generates an UNKNOWN dictionary entry and returns
   * a parse with it.
   *
   * @param word input word.
   * @return WordAnalysis list.
   */
  private WordAnalysis analyzeWithoutCache(String word) {
    var tokenizedInput = mweAnalyzer != null ? TextUtil.normalizeQuotesHyphens(word) : word;
    var tokens = tokenizer.tokenize(tokenizedInput);
    if (mweAnalyzer != null && !tokens.isEmpty()) {
      var mweMatch = mweAnalyzer.analyzeSingleExpression(tokens, this);
      if (mweMatch != null) {
        return word.equals(tokenizedInput)
            ? mweMatch
            : new WordAnalysis(word, mweMatch.getNormalizedInput(), mweMatch.getAnalysisResults());
      }
    }
    if (tokens.size() != 1) {
      if (tokens.size() > 1
          && TurkishAlphabet.INSTANCE.containsApostrophe(word)
          && !word.contains(" ")) {
        return analyzeWithoutCache(
            new Token(word, Token.Type.WordAlphanumerical, 0, word.length() - 1));
      }
      return new WordAnalysis(word, word, List.of());
    }
    return analyzeWithoutCache(tokens.getFirst());
  }

  public static String normalizeForAnalysis(String word) {
    return TurkishAlphabet.INSTANCE.normalizeCircumflex(normalizePreservingCircumflex(word));
  }

  private static String normalizePreservingCircumflex(String word) {
    // TODO: This may cause problems for some foreign words with letter I.
    String s = word.toLowerCase(Turkish.LOCALE);
    String noDot = s.replace(".", "");
    if (noDot.length() == 0) {
      noDot = s;
    }
    return TextUtil.normalizeApostrophes(noDot);
  }

  private WordAnalysis analyzeWithoutCache(Token token) {

    var word = token.getText();
    var rawNormalized = normalizePreservingCircumflex(word);
    if (rawNormalized.isEmpty()) {
      return WordAnalysis.EMPTY_INPUT_RESULT;
    }

    // normalizeCircumflex returns the exact same String reference when no circumflex is present.
    var s = TurkishAlphabet.INSTANCE.normalizeCircumflex(rawNormalized);
    boolean hasCircumflex = s != rawNormalized;

    List<SingleAnalysis> result;

    if (TurkishAlphabet.INSTANCE.containsApostrophe(rawNormalized)) {
      rawNormalized = TurkishAlphabet.INSTANCE.normalizeApostrophe(rawNormalized);
      s = hasCircumflex ? TurkishAlphabet.INSTANCE.normalizeApostrophe(s) : rawNormalized;
      result = rawNormalized.length() > 1
          ? analyzeWordsWithApostrophe(rawNormalized)
          : analyzer.analyze(rawNormalized, s, hasCircumflex);
    } else {
      result = analyzer.analyze(rawNormalized, s, hasCircumflex);
    }

    if (result.size() == 0 && useUnidentifiedTokenAnalyzer) {
      result = unidentifiedTokenAnalyzer.analyze(token);
    } else if (useUnidentifiedTokenAnalyzer
        && s.indexOf('\'') > 0
        && !word.isEmpty()
        && Character.isUpperCase(word.charAt(0))
        && shouldAddProperNounForApostrophe(s, result)) {
      for (SingleAnalysis prop : unidentifiedTokenAnalyzer.analyze(token)) {
        SecondaryPos sPos = prop.getDictionaryItem().secondaryPos;
        if ((sPos == SecondaryPos.ProperNoun || sPos == SecondaryPos.Abbreviation)
            && !result.contains(prop)) {
          result.add(prop);
        }
      }
    }

    if (result.isEmpty() && rawNormalized.indexOf('\'') > 0) {
      result = analyzeWordsWithInternalApostrophe(rawNormalized);
    }

    if (result.size() == 1 && result.get(0).getDictionaryItem().isUnknown()) {
      result = Collections.emptyList();
    }

    return new WordAnalysis(word, s, result);
  }

  public List<SingleAnalysis> analyzeWordsWithApostrophe(String word) {

    int index = word.lastIndexOf('\'');

    if (index <= 0 || index == word.length() - 1) {
      return Collections.emptyList();
    }

    StemAndEnding se = new StemAndEnding(
        word.substring(0, index),
        word.substring(index + 1));

    String stem = normalizeApostropheStem(se.stem);

    String withoutQuote = word.replace("'", "");

    List<SingleAnalysis> noQuotesParses = analyzer.analyze(withoutQuote);
    if (noQuotesParses.size() == 0) {
      return Collections.emptyList();
    }

    // TODO: this is somewhat a hack.Correct here once we decide what to do about
    // words like "Hastanesi'ne". Should we accept Hastanesi or Hastane?
    return noQuotesParses.stream()
        .filter(
            a -> a.getDictionaryItem().primaryPos == PrimaryPos.Noun &&
                (a.containsMorpheme(TurkishMorphotactics.p3sg)
                    || (ignoreDiacriticsInAnalysis
                        ? TurkishAlphabet.INSTANCE.equalsIgnoreDiacritics(a.getStem(), stem)
                        : a.getStem().equals(stem))))
        .collect(Collectors.toList());
  }

  private List<SingleAnalysis> analyzeWordsWithInternalApostrophe(String word) {
    int index = word.indexOf('\'');
    if (index <= 0 || index >= word.length() - 2 || word.indexOf('\'', index + 1) >= 0) {
      return Collections.emptyList();
    }
    String withoutQuote = word.substring(0, index) + word.substring(index + 1);
    List<SingleAnalysis> parses = analyzer.analyze(withoutQuote);
    if (parses.isEmpty()) {
      return Collections.emptyList();
    }
    List<SingleAnalysis> matched = new ArrayList<>(parses.size());
    for (SingleAnalysis a : parses) {
      if (a.getStem().length() >= index + 2) {
        matched.add(a);
      }
    }
    return matched;
  }

  public List<WordAnalysis> analyzeSentence(String sentence) {
    String normalized = TextUtil.normalizeQuotesHyphens(sentence);
    List<Token> tokens = tokenizer.tokenize(normalized);
    if (mweAnalyzer != null) {
      return mweAnalyzer.analyzeSentenceTokens(tokens, mweMode, this);
    }
    List<WordAnalysis> result = new ArrayList<>(tokens.size());
    for (Token token : tokens) {
      result.add(analyze(token));
    }
    return result;
  }

  public SentenceAnalysis disambiguate(String sentence, List<WordAnalysis> sentenceAnalysis) {
    SentenceAnalysis base = getAmbiguityResolver().disambiguate(sentence, sentenceAnalysis);
    return mweAnalyzer != null ? mweAnalyzer.resolveSentenceSpans(base) : base;
  }

  /**
   * Applies morphological analysis and disambiguation to a sentence.
   *
   * @param sentence Sentence.
   * @return SentenceAnalysis instance.
   */
  public SentenceAnalysis analyzeAndDisambiguate(String sentence) {
    return disambiguate(sentence, analyzeSentence(sentence));
  }

  public AnalysisCache getCache() {
    return cache;
  }

  public WordGenerator getWordGenerator() {
    return wordGenerator;
  }

  public WordGenerator getWordGenerator(TurkishMorphotactics morphotactics) {
    return new WordGenerator(morphotactics);
  }

  /**
   * Returns a builder initialized with an empty {@link RootLexicon}. Call
   * {@link Builder#useDefaultLexicon()} or {@link Builder#setLexicon(RootLexicon)} before
   * {@link Builder#build()}, or use {@link #createWithDefaults()}.
   */
  public static Builder builder() {
    return new Builder();
  }

  public static Builder builder(RootLexicon lexicon) {
    return new Builder().setLexicon(lexicon);
  }

  public static class Builder {

    RootLexicon lexicon = new RootLexicon();
    TurkishMorphotactics morphotactics;
    boolean useDynamicCache = true;
    boolean useUnidentifiedTokenAnalyzer = true;
    AnalysisCache cache;
    AmbiguityResolver ambiguityResolver;
    TurkishTokenizer tokenizer = TurkishTokenizer.DEFAULT;
    boolean informalAnalysis = false;
    boolean ignoreDiacriticsInAnalysis = false;
    MweConfig mweConfig;

    public Builder setLexicon(RootLexicon lexicon) {
      this.lexicon = lexicon;
      return this;
    }

    public Builder useDefaultLexicon() {
      this.lexicon = RootLexicon.getDefault();
      return this;
    }

    public Builder setLexicon(String... dictionaryLines) {
      this.lexicon = RootLexicon.fromLines(dictionaryLines);
      return this;
    }

    public Builder useInformalAnalysis() {
      this.informalAnalysis = true;
      return this;
    }

    /**
     * Reuses an existing {@link TurkishMorphotactics} instance and its {@link RootLexicon}.
     * Call {@link #disableUnidentifiedTokenAnalyzer()} when sharing concurrently across instances.
     */
    public Builder setMorphotactics(TurkishMorphotactics morphotactics) {
      this.morphotactics = morphotactics;
      return this;
    }

    public Builder ignoreDiacriticsInAnalysis() {
      this.ignoreDiacriticsInAnalysis = true;
      return this;
    }

    /** Enables Multi-Word Expression (MWE) analysis with {@link MweConfig#defaults()} ({@link MweMode#SPAN}). */
    public Builder enableMultiWordExpressions() {
      return enableMultiWordExpressions(MweConfig.defaults());
    }

    /** Enables Multi-Word Expression (MWE) analysis with the specified Layer-1 {@link MweMode}. */
    public Builder enableMultiWordExpressions(MweMode mode) {
      return enableMultiWordExpressions(MweConfig.ofMode(mode));
    }

    /** Enables Multi-Word Expression (MWE) analysis with an explicit {@link MweConfig}. */
    public Builder enableMultiWordExpressions(MweConfig config) {
      this.mweConfig = Objects.requireNonNull(config, "config");
      return this;
    }

    public Builder setCache(AnalysisCache cache) {
      this.cache = cache;
      return this;
    }

    public Builder setAmbiguityResolver(AmbiguityResolver ambiguityResolver) {
      this.ambiguityResolver = ambiguityResolver;
      return this;
    }

    public Builder setTokenizer(TurkishTokenizer tokenizer) {
      this.tokenizer = tokenizer;
      return this;
    }

    public Builder disableCache() {
      useDynamicCache = false;
      return this;
    }

    public Builder disableUnidentifiedTokenAnalyzer() {
      useUnidentifiedTokenAnalyzer = false;
      return this;
    }

    public TurkishMorphology build() {
      return new TurkishMorphology(this);
    }
  }

  private static String normalizeApostropheStem(String rawStem) {
    return TurkishAlphabet.INSTANCE.normalizeCircumflex(
        TextUtil.normalizeApostrophes(rawStem.toLowerCase(Turkish.LOCALE)).replace("'", ""));
  }

  private boolean shouldAddProperNounForApostrophe(String normalized, List<SingleAnalysis> result) {
    int index = normalized.lastIndexOf('\'');
    if (index <= 0 || index == normalized.length() - 1) {
      return false;
    }
    String stem = normalizeApostropheStem(normalized.substring(0, index));
    boolean hasDirectCommonNounStem = false;
    for (SingleAnalysis a : result) {
      SecondaryPos sPos = a.getDictionaryItem().secondaryPos;
      if (sPos != SecondaryPos.None && sPos != SecondaryPos.Time) {
        return false;
      }
      if (a.getStem().equals(stem)
          && !a.getDictionaryItem().hasAttribute(RootAttribute.CompoundP3sg)) {
        hasDirectCommonNounStem = true;
      }
    }
    return hasDirectCommonNounStem;
  }
}
