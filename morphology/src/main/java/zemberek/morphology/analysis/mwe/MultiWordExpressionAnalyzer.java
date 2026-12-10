package zemberek.morphology.analysis.mwe;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.IntFunction;
import java.util.function.IntPredicate;
import java.util.stream.Collectors;
import zemberek.core.text.TextUtil;
import zemberek.core.turkish.PrimaryPos;
import zemberek.core.turkish.RootAttribute;
import zemberek.core.turkish.SecondaryPos;
import zemberek.core.turkish.Turkish;
import zemberek.core.turkish.TurkishAlphabet;
import zemberek.morphology.TurkishMorphology;
import zemberek.morphology.analysis.RuleBasedAnalyzer;
import zemberek.morphology.analysis.SentenceAnalysis;
import zemberek.morphology.analysis.SentenceWordAnalysis;
import zemberek.morphology.analysis.SingleAnalysis;
import zemberek.morphology.analysis.StemTransitions;
import zemberek.morphology.analysis.WordAnalysis;
import zemberek.morphology.lexicon.DictionaryItem;
import zemberek.morphology.lexicon.RootLexicon;
import zemberek.morphology.morphotactics.Morpheme;
import zemberek.morphology.morphotactics.StemTransition;
import zemberek.morphology.morphotactics.TurkishMorphotactics;
import zemberek.tokenization.Token;

/**
 * Thread-safe Layer-1 Multi-Word Expression (MWE) analyzer supporting both {@link MweMode#SPAN}
 * (1-to-1 token preservation with stand-off {@link MweSpan} emission and {@code CompoundP3sg}
 * disambiguation guidance) and {@link MweMode#MERGE} (contiguous unit collapsing with
 * {@link SingleAnalysis#getMweType()}).
 */
public final class MultiWordExpressionAnalyzer {

  private static final TurkishAlphabet ALPHABET = TurkishAlphabet.INSTANCE;

  private record CompiledEntry(
      MultiWordExpression mwe,
      Locale locale,
      List<StemTransition> headTransitions) {}

  private record PrefixMatch(int prefixLength, List<CompiledEntry> entries) {}

  private record SpanMatch(int tokenCount, WordAnalysis analysis) {}

  private record SpanHeadEvaluation(
      MultiWordExpression primaryMwe,
      List<SingleAnalysis> headOnlyAnalyses) {}

  private record MRedupCandidate(
      String fullLemma,
      WordAnalysis mergedAnalysis,
      List<SingleAnalysis> singleEchoAnalyses) {}

  public record SpanResolution(
      List<SentenceWordAnalysis> refinedWords,
      List<MweSpan> candidateSpans) {}

  private static final class TrieNode {
    final Map<String, TrieNode> children = new HashMap<>();
    final List<CompiledEntry> entries = new ArrayList<>();
  }

  private final MultiWordExpressionLexicon mweLexicon;
  private final RuleBasedAnalyzer analyzer;
  private final StemTransitions stemTransitions;
  private final boolean ignoreDiacritics;
  private final boolean enableProductiveMReduplication;
  private final TrieNode trieRoot;

  public MultiWordExpressionAnalyzer(
      MultiWordExpressionLexicon mweLexicon,
      TurkishMorphotactics morphotactics,
      RuleBasedAnalyzer analyzer,
      boolean ignoreDiacritics,
      boolean enableProductiveMReduplication) {
    this.mweLexicon = Objects.requireNonNull(mweLexicon, "mweLexicon");
    this.analyzer = Objects.requireNonNull(analyzer, "analyzer");
    this.stemTransitions = Objects.requireNonNull(morphotactics, "morphotactics").getStemTransitions();
    this.ignoreDiacritics = ignoreDiacritics;
    this.enableProductiveMReduplication = enableProductiveMReduplication;
    this.trieRoot = buildTrie(mweLexicon, morphotactics.getRootLexicon(), stemTransitions);
  }

  public MultiWordExpressionLexicon getMweLexicon() {
    return mweLexicon;
  }

  public boolean isProductiveMReduplicationEnabled() {
    return enableProductiveMReduplication;
  }

  /** Dispatches sentence token analysis according to the configured {@link MweMode}. */
  public List<WordAnalysis> analyzeSentenceTokens(
      List<Token> tokens, MweMode mode, TurkishMorphology morphology) {
    return mode == MweMode.MERGE
        ? analyzeTokens(tokens, morphology)
        : analyzeTokensSpanMode(tokens, morphology);
  }

  /**
   * {@link MweMode#MERGE}: Collapses recognized contiguous Layer-1 MWE spans into unified
   * {@link WordAnalysis} items carrying {@link SingleAnalysis#getMweType()}.
   */
  public List<WordAnalysis> analyzeTokens(List<Token> tokens, TurkishMorphology morphology) {
    if (tokens == null || tokens.isEmpty()) {
      return List.of();
    }
    var result = new ArrayList<WordAnalysis>(tokens.size());
    for (int i = 0, n = tokens.size(); i < n; ) {
      var span = matchAt(tokens, i, morphology);
      if (span != null) {
        result.add(span.analysis());
        i += span.tokenCount();
      } else {
        result.add(morphology.analyze(tokens.get(i)));
        i++;
      }
    }
    return result;
  }

  /**
   * {@link MweMode#SPAN}: Preserves strict 1-to-1 alignment with {@code tokens} while rescuing
   * otherwise-OOV MWE heads/echoes ({@code "cuburlardan"}, {@code "Stokes'tan"}, {@code "mitaplar"})
   * and single-token hyphenated MWEs ({@code "Runge-Kutta'nın"}).
   */
  public List<WordAnalysis> analyzeTokensSpanMode(List<Token> tokens, TurkishMorphology morphology) {
    if (tokens == null || tokens.isEmpty()) {
      return List.of();
    }
    int n = tokens.size();
    var result = new ArrayList<WordAnalysis>(n);

    for (int i = 0; i < n; ) {
      // 1. Single-token hyphenated MWE ("Runge-Kutta'nın") keeps 1-to-1 token count directly.
      var hyphen = tryHyphenatedMwe(tokens.get(i));
      if (hyphen != null) {
        result.add(hyphen);
        i++;
        continue;
      }

      // 2. Multi-token dictionary MWE span: keep 1-to-1 tokens and enrich OOV/proper heads.
      int dictAdvance = appendSpanModeDictionaryMatch(tokens, i, morphology, result);
      if (dictAdvance > 0) {
        i += dictAdvance;
        continue;
      }

      // 3. Productive m-reduplication ("kitap mitaplar"): rescue OOV echo token on the right.
      if (enableProductiveMReduplication && i + 1 < n) {
        var mRedup = matchProductiveMReduplication(tokens.get(i), tokens.get(i + 1), morphology);
        if (mRedup != null) {
          result.add(morphology.analyze(tokens.get(i)));
          var secondTok = tokens.get(i + 1);
          var secondNorm = MultiWordExpressionLexicon.normalizeToken(secondTok.getText());
          result.add(new WordAnalysis(secondTok.getText(), secondNorm, mRedup.singleEchoAnalyses()));
          i += 2;
          continue;
        }
      }

      result.add(morphology.analyze(tokens.get(i)));
      i++;
    }
    return result;
  }

  /** Appends 1-to-1 analyses for the longest matching dictionary MWE at {@code startIdx}, returning span length or 0. */
  private int appendSpanModeDictionaryMatch(
      List<Token> tokens,
      int startIdx,
      TurkishMorphology morphology,
      List<WordAnalysis> out) {
    var prefixMatches = collectPrefixMatches(
        startIdx,
        tokens.size(),
        idx -> tokens.get(idx).getText(),
        idx -> isWordLike(tokens.get(idx)));

    for (var match : prefixMatches.reversed()) {
      int headIdx = startIdx + match.prefixLength();
      var headTok = tokens.get(headIdx);
      if (!isWordLike(headTok)) {
        continue;
      }
      var eval = evaluateHeadTokenForSpan(match.entries(), headTok.getText());
      if (eval == null) {
        continue;
      }
      for (int t = startIdx; t < headIdx; t++) {
        var wa = morphology.analyze(tokens.get(t));
        if (!wa.isCorrect()) {
          wa = synthesizeUnknownPrefixAnalysis(tokens.get(t), eval.primaryMwe());
        }
        out.add(wa);
      }
      var baseHeadWa = morphology.analyze(headTok);
      out.add(enrichSpanHeadAnalysis(baseHeadWa, eval.headOnlyAnalyses(), eval.primaryMwe()));
      return match.prefixLength() + 1;
    }
    return 0;
  }

  /** Resolves Layer-1 spans onto a disambiguated {@link SentenceAnalysis} and numbers IDs {@code 1..K}. */
  public SentenceAnalysis resolveSentenceSpans(SentenceAnalysis base) {
    var l1 = resolveLayer1Spans(base.getWordAnalyses());
    if (l1.candidateSpans().isEmpty() && l1.refinedWords() == base.getWordAnalyses()) {
      return base;
    }
    return new SentenceAnalysis(
        base.getSentence(),
        l1.refinedWords(),
        MweSpan.sortAndAssignIds(l1.candidateSpans()));
  }

  /**
   * Resolves unnumbered Layer-1 {@link MweSpan} candidates over disambiguated words and refines
   * {@code CompoundP3sg} / {@code ProperNoun} head readings.
   */
  public SpanResolution resolveLayer1Spans(List<SentenceWordAnalysis> disambiguated) {
    if (disambiguated == null || disambiguated.isEmpty()) {
      return new SpanResolution(List.of(), List.of());
    }
    int n = disambiguated.size();
    var refined = new ArrayList<SentenceWordAnalysis>(disambiguated);
    var spans = new ArrayList<MweSpan>();

    for (int i = 0; i < n; ) {
      // 1. Already-merged MWE token (MweMode.MERGE or single-token hyphenated MWE).
      if (refined.get(i).getBestAnalysis().isMwe()) {
        resolveMergedTokenAt(refined, i, spans);
        i++;
        continue;
      }

      // 2. Multi-token dictionary MWE in 1-to-1 MweMode.SPAN.
      int dictLen = resolveDictionarySpanAt(refined, i, spans);
      if (dictLen > 0) {
        i += dictLen;
        continue;
      }

      // 3. Productive m-reduplication in 1-to-1 MweMode.SPAN (inspects existing analyses directly).
      if (enableProductiveMReduplication && i + 1 < n
          && resolveMRedupSpanAt(refined, i, spans)) {
        i += 2;
        continue;
      }

      i++;
    }
    return new SpanResolution(List.copyOf(refined), List.copyOf(spans));
  }

  /** Refines {@code CompoundP3sg} reading and emits a single-slot span for an already-merged MWE token. */
  private static void resolveMergedTokenAt(
      List<SentenceWordAnalysis> refined, int index, List<MweSpan> spans) {
    var swa = refined.get(index);
    var best = swa.getBestAnalysis();
    if (best.getDictionaryItem().hasAttribute(RootAttribute.CompoundP3sg)) {
      swa = preferCompoundP3sgParse(swa);
      refined.set(index, swa);
      best = swa.getBestAnalysis();
    }
    spans.add(MweSpan.candidate(
        best.getMweType(), best.getDictionaryItem().lemma, new int[]{index}, index, List.of()));
  }

  /** Matches the longest contextually compatible dictionary MWE at {@code startIdx} in {@code SPAN} mode. */
  private int resolveDictionarySpanAt(
      List<SentenceWordAnalysis> refined, int startIdx, List<MweSpan> spans) {
    var prefixMatches = collectPrefixMatches(
        startIdx,
        refined.size(),
        idx -> refined.get(idx).getWordAnalysis().getInput(),
        idx -> {
          var b = refined.get(idx).getBestAnalysis();
          return !b.isMwe() && b.getDictionaryItem().primaryPos != PrimaryPos.Punctuation;
        });

    for (var match : prefixMatches.reversed()) {
      int headIdx = startIdx + match.prefixLength();
      var headSwa = refined.get(headIdx);
      var headSurf = headSwa.getWordAnalysis().getInput();

      for (var entry : match.entries()) {
        var headParses = analyzeHeadText(headSurf, entry.locale(), entry.headTransitions());
        if (!headParses.isEmpty() && isContextuallyCompatibleInSpanMode(entry.mwe(), headSwa)) {
          var chosen = entry.mwe();
          refined.set(headIdx, refineSpanHeadBestAnalysis(chosen, headSwa));
          int len = match.prefixLength() + 1;
          int[] indices = new int[len];
          for (int k = 0; k < len; k++) {
            indices[k] = startIdx + k;
          }
          spans.add(MweSpan.candidate(chosen.type(), chosen.lemma(), indices, headIdx, List.of()));
          return len;
        }
      }
    }
    return 0;
  }

  /** Detects productive {@code m}-reduplication from already-analyzed 1-to-1 {@link SentenceWordAnalysis} pairs. */
  private boolean resolveMRedupSpanAt(
      List<SentenceWordAnalysis> refined, int index, List<MweSpan> spans) {
    var firstSwa = refined.get(index);
    var secondSwa = refined.get(index + 1);
    var secondBest = secondSwa.getBestAnalysis();
    // Echo tokens synthesized in analyzeTokensSpanMode carry RootAttribute.Runtime and start with 'm'.
    if (secondBest.isUnknown() || !secondBest.getDictionaryItem().hasAttribute(RootAttribute.Runtime)) {
      return false;
    }
    var firstRaw = firstSwa.getWordAnalysis().getInput();
    var secondRaw = secondSwa.getWordAnalysis().getInput();
    var first = MultiWordExpressionLexicon.normalizeToken(firstRaw);
    var second = MultiWordExpressionLexicon.normalizeToken(secondRaw);
    if (first.length() < 3 || first.charAt(0) == 'm' || !second.startsWith("m")) {
      return false;
    }
    var echoStem = ALPHABET.isVowel(first.charAt(0)) ? "m" + first : "m" + first.substring(1);
    if (!matchesEchoPrefix(second, echoStem) || isKnownLexiconWord(second, secondRaw)) {
      return false;
    }

    String baseLemma = null;
    var firstBest = firstSwa.getBestAnalysis();
    if (isEligibleMRedupBase(firstBest)) {
      baseLemma = firstBest.getDictionaryItem().lemma;
    } else {
      for (var alt : firstSwa.getWordAnalysis()) {
        if (isEligibleMRedupBase(alt)) {
          baseLemma = alt.getDictionaryItem().lemma;
          break;
        }
      }
    }
    if (baseLemma == null) {
      return false;
    }
    spans.add(MweSpan.candidate(
        MweType.PRODUCTIVE_M_REDUP,
        baseLemma + " " + echoStem,
        new int[]{index, index + 1},
        index + 1,
        List.of()));
    return true;
  }

  /**
   * Analyzes an entire token list as a single MWE span (used by {@code morphology.analyze(String)}).
   * Returns {@code null} unless the MWE covers every token in {@code tokens}.
   */
  public WordAnalysis analyzeSingleExpression(List<Token> tokens, TurkishMorphology morphology) {
    if (tokens == null || tokens.isEmpty()) {
      return null;
    }
    var span = matchAt(tokens, 0, morphology);
    return (span != null && span.tokenCount() == tokens.size()) ? span.analysis() : null;
  }

  private SpanMatch matchAt(List<Token> tokens, int index, TurkishMorphology morphology) {
    var dictMatch = matchLongestDictionaryMwe(tokens, index);
    if (dictMatch != null) {
      return dictMatch;
    }
    var hyphenMatch = tryHyphenatedMwe(tokens.get(index));
    if (hyphenMatch != null) {
      return new SpanMatch(1, hyphenMatch);
    }
    if (enableProductiveMReduplication && index + 1 < tokens.size()) {
      var redupMatch = matchProductiveMReduplication(
          tokens.get(index), tokens.get(index + 1), morphology);
      if (redupMatch != null) {
        return new SpanMatch(2, redupMatch.mergedAnalysis());
      }
    }
    return null;
  }

  /** Shared prefix-Trie stepper used by both raw {@link Token} and disambiguated word sequences. */
  private List<PrefixMatch> collectPrefixMatches(
      int startIdx,
      int totalSize,
      IntFunction<String> surfaceAt,
      IntPredicate isEligibleToken) {
    if (mweLexicon.isEmpty() || startIdx + 1 >= totalSize) {
      return List.of();
    }
    int maxPrefixLen = Math.min(mweLexicon.getMaxTokenCount() - 1, totalSize - startIdx - 1);
    var prefixMatches = new ArrayList<PrefixMatch>(maxPrefixLen);

    var node = trieRoot;
    for (int offset = 0; offset < maxPrefixLen; offset++) {
      int idx = startIdx + offset;
      if (!isEligibleToken.test(idx)) {
        break;
      }
      node = stepTrie(node, surfaceAt.apply(idx));
      if (node == null) {
        break;
      }
      if (!node.entries.isEmpty()) {
        prefixMatches.add(new PrefixMatch(offset + 1, node.entries));
      }
    }
    return prefixMatches;
  }

  private SpanMatch matchLongestDictionaryMwe(List<Token> tokens, int startIdx) {
    var prefixMatches = collectPrefixMatches(
        startIdx,
        tokens.size(),
        idx -> tokens.get(idx).getText(),
        idx -> isWordLike(tokens.get(idx)));
    for (var match : prefixMatches.reversed()) {
      var headToken = tokens.get(startIdx + match.prefixLength());
      if (!isWordLike(headToken)) {
        continue;
      }
      var analyses = analyzeCandidates(match.entries(), headToken.getText());
      if (!analyses.isEmpty()) {
        int spanLen = match.prefixLength() + 1;
        var surface = tokens.subList(startIdx, startIdx + spanLen).stream()
            .map(Token::getText)
            .collect(Collectors.joining(" "));
        var normalized = normalizeDisplay(surface, displayLocaleFor(analyses));
        return new SpanMatch(spanLen, new WordAnalysis(surface, normalized, analyses));
      }
    }
    return null;
  }

  /** Matches a single hyphenated token (e.g. {@code "Runge-Kutta'nın"}) against 2-word MWEs. */
  public WordAnalysis tryHyphenatedMwe(Token token) {
    if (mweLexicon.isEmpty()) {
      return null;
    }
    var text = token.getText();
    int dash = text.indexOf('-');
    if (dash <= 0 || dash >= text.length() - 1 || text.indexOf('-', dash + 1) >= 0) {
      return null;
    }
    var left = text.substring(0, dash);
    var node = stepTrie(trieRoot, left);
    if (node == null || node.entries.isEmpty()) {
      return null;
    }
    var right = text.substring(dash + 1);
    var analyses = analyzeCandidates(node.entries, right);
    if (analyses.isEmpty()) {
      return null;
    }
    var normalized = normalizeDisplay(left + " " + right, displayLocaleFor(analyses));
    return new WordAnalysis(text, normalized, analyses);
  }

  private List<SingleAnalysis> analyzeCandidates(List<CompiledEntry> candidates, String headSurface) {
    var combined = new LinkedHashSet<SingleAnalysis>();
    for (var entry : candidates) {
      for (var headAnalysis : analyzeHeadText(headSurface, entry.locale(), entry.headTransitions())) {
        var fullStem = entry.mwe().normalizedPrefix() + " " + headAnalysis.getStem();
        combined.add(headAnalysis.copyFor(entry.mwe().fullItem(), fullStem, entry.mwe().type()));
      }
    }
    return combined.isEmpty() ? List.of() : List.copyOf(combined);
  }

  /** Evaluates head transitions once for {@code SPAN} mode, returning primary MWE + single-word head parses. */
  private SpanHeadEvaluation evaluateHeadTokenForSpan(
      List<CompiledEntry> candidates, String headSurface) {
    var combined = new LinkedHashSet<SingleAnalysis>();
    MultiWordExpression primary = null;
    for (var entry : candidates) {
      var headParses = analyzeHeadText(headSurface, entry.locale(), entry.headTransitions());
      if (headParses.isEmpty()) {
        continue;
      }
      if (primary == null) {
        primary = entry.mwe();
      }
      for (var ha : headParses) {
        if (entry.mwe().secondaryPos() == SecondaryPos.ProperNoun
            && ha.getDictionaryItem().secondaryPos != SecondaryPos.ProperNoun) {
          var propHead = new DictionaryItem(
              entry.mwe().headItem().lemma,
              entry.mwe().headItem().root,
              entry.mwe().headItem().pronunciation,
              PrimaryPos.Noun,
              SecondaryPos.ProperNoun,
              EnumSet.copyOf(entry.mwe().headItem().attributes));
          combined.add(ha.copyFor(propHead, ha.getStem()));
        } else {
          combined.add(ha);
        }
      }
    }
    return primary == null ? null : new SpanHeadEvaluation(primary, List.copyOf(combined));
  }

  private static WordAnalysis synthesizeUnknownPrefixAnalysis(
      Token token, MultiWordExpression mwe) {
    var raw = token.getText();
    var locale = mwe.fullItem().hasAttribute(RootAttribute.LocaleEn) ? Locale.ENGLISH : Turkish.LOCALE;
    var norm = MultiWordExpressionLexicon.normalizeToken(raw, locale);
    var pos = mwe.type() == MweType.PROPER ? PrimaryPos.Noun : mwe.primaryPos();
    var sec = mwe.type() == MweType.PROPER ? SecondaryPos.ProperNoun : SecondaryPos.None;
    var lemma = sec == SecondaryPos.ProperNoun ? raw : norm;
    var item = new DictionaryItem(lemma, norm, norm, pos, sec, EnumSet.of(RootAttribute.Runtime));
    var rootMorpheme = switch (pos) {
      case Adjective -> TurkishMorphotactics.adj;
      case Adverb -> TurkishMorphotactics.adv;
      case Conjunction -> TurkishMorphotactics.conj;
      case PostPositive -> TurkishMorphotactics.postp;
      case Determiner -> TurkishMorphotactics.det;
      default -> TurkishMorphotactics.noun;
    };
    var morphemes = pos == PrimaryPos.Noun
        ? List.of(
            new SingleAnalysis.MorphemeData(rootMorpheme, norm),
            new SingleAnalysis.MorphemeData(TurkishMorphotactics.a3sg, ""))
        : List.of(new SingleAnalysis.MorphemeData(rootMorpheme, norm));
    return new WordAnalysis(raw, norm, List.of(new SingleAnalysis(item, morphemes, new int[]{0})));
  }

  private static WordAnalysis enrichSpanHeadAnalysis(
      WordAnalysis baseWa,
      List<SingleAnalysis> headOnlyAnalyses,
      MultiWordExpression mwe) {
    if (!baseWa.isCorrect()) {
      return new WordAnalysis(baseWa.getInput(), baseWa.getNormalizedInput(), headOnlyAnalyses);
    }
    boolean needsProperEnrichment = mwe.secondaryPos() == SecondaryPos.ProperNoun
        && baseWa.stream().noneMatch(a -> a.getDictionaryItem().secondaryPos == SecondaryPos.ProperNoun);
    if (!needsProperEnrichment) {
      return baseWa;
    }
    var merged = new LinkedHashSet<SingleAnalysis>(baseWa.getAnalysisResults());
    merged.addAll(headOnlyAnalyses);
    return new WordAnalysis(baseWa.getInput(), baseWa.getNormalizedInput(), List.copyOf(merged));
  }

  private static boolean isContextuallyCompatibleInSpanMode(
      MultiWordExpression mwe, SentenceWordAnalysis headSwa) {
    var best = headSwa.getBestAnalysis();
    if (best.isUnknown()) {
      return false;
    }
    // Reject nominal verb-derived compound spans when the head was disambiguated as a literal verb
    // (e.g. imperative "Marketten ekmek al, hemen gel git").
    return !(mwe.type() == MweType.COMPOUND
        && mwe.primaryPos() == PrimaryPos.Noun
        && best.getDictionaryItem().primaryPos == PrimaryPos.Verb
        && best.groupCount() == 1);
  }

  private static SentenceWordAnalysis refineSpanHeadBestAnalysis(
      MultiWordExpression mwe, SentenceWordAnalysis headSwa) {
    var best = headSwa.getBestAnalysis();
    if (mwe.secondaryPos() == SecondaryPos.ProperNoun
        && best.getDictionaryItem().secondaryPos != SecondaryPos.ProperNoun) {
      Morpheme targetCase = extractCase(best);
      for (var alt : headSwa.getWordAnalysis()) {
        if (alt.getDictionaryItem().secondaryPos == SecondaryPos.ProperNoun
            && extractCase(alt) == targetCase) {
          return new SentenceWordAnalysis(alt, headSwa.getWordAnalysis());
        }
      }
    }
    return mwe.hasCompoundP3sg() ? preferCompoundP3sgParse(headSwa) : headSwa;
  }

  private static SentenceWordAnalysis preferCompoundP3sgParse(SentenceWordAnalysis swa) {
    var best = swa.getBestAnalysis();
    if (!best.containsMorpheme(TurkishMorphotactics.p3sg)
        && (best.containsMorpheme(TurkishMorphotactics.p3pl)
            || best.containsMorpheme(TurkishMorphotactics.p2sg))) {
      Morpheme targetCase = extractCase(best);
      String surf = best.surfaceForm();
      for (var alt : swa.getWordAnalysis()) {
        if (alt.containsMorpheme(TurkishMorphotactics.p3sg)
            && extractCase(alt) == targetCase
            && alt.surfaceForm().equals(surf)) {
          return new SentenceWordAnalysis(alt, swa.getWordAnalysis());
        }
      }
    }
    return swa;
  }

  private static Morpheme extractCase(SingleAnalysis analysis) {
    Morpheme c = null;
    for (var md : analysis.getGroup(0).getMorphemes()) {
      var m = md.morpheme;
      if (m == TurkishMorphotactics.acc
          || m == TurkishMorphotactics.dat
          || m == TurkishMorphotactics.loc
          || m == TurkishMorphotactics.abl
          || m == TurkishMorphotactics.ins
          || m == TurkishMorphotactics.gen
          || m == TurkishMorphotactics.equ) {
        c = m;
      }
    }
    return c;
  }

  private List<SingleAnalysis> analyzeHeadText(
      String headText, Locale locale, List<StemTransition> candidates) {
    var normalized = TextUtil.normalizeApostrophes(headText.toLowerCase(locale));
    if (!containsDigit(normalized)) {
      var withoutDots = normalized.replace(".", "");
      if (!withoutDots.isEmpty()) {
        normalized = withoutDots;
      }
    }
    if (normalized.isEmpty()) {
      return List.of();
    }
    if (!ALPHABET.containsApostrophe(normalized)) {
      return analyzer.analyzeWithCandidates(normalized, candidates);
    }

    var normQuote = ALPHABET.normalizeApostrophe(normalized);
    int quoteIdx = normQuote.lastIndexOf('\'');
    if (quoteIdx <= 0 || quoteIdx == normQuote.length() - 1) {
      return List.of();
    }
    var stemPart = ALPHABET.normalizeCircumflex(normQuote.substring(0, quoteIdx).replace("'", ""));
    var withoutQuote = normQuote.replace("'", "");
    return analyzer.analyzeWithCandidates(withoutQuote, candidates).stream()
        .filter(a -> isValidApostropheHeadParse(a, stemPart))
        .toList();
  }

  private static boolean containsDigit(String s) {
    for (int i = 0; i < s.length(); i++) {
      if (Character.isDigit(s.charAt(i))) {
        return true;
      }
    }
    return false;
  }

  private boolean isValidApostropheHeadParse(SingleAnalysis analysis, String expectedStem) {
    if (analysis.getDictionaryItem().primaryPos != PrimaryPos.Noun) {
      return false;
    }
    if (analysis.containsMorpheme(TurkishMorphotactics.p3sg)) {
      return true;
    }
    return ignoreDiacritics
        ? ALPHABET.equalsIgnoreDiacritics(analysis.getStem(), expectedStem)
        : analysis.getStem().equals(expectedStem);
  }

  /**
   * Rule-based productive Turkish {@code m}-reduplication ({@code kitap mitaplar}, {@code kitap mitabı},
   * {@code ekmek mekmekten}, {@code şehir mehri}) when the second word is not in the standard lexicon.
   */
  private MRedupCandidate matchProductiveMReduplication(
      Token firstToken, Token secondToken, TurkishMorphology morphology) {
    if (firstToken.getType() != Token.Type.Word || secondToken.getType() != Token.Type.Word) {
      return null;
    }
    var first = MultiWordExpressionLexicon.normalizeToken(firstToken.getText());
    var second = MultiWordExpressionLexicon.normalizeToken(secondToken.getText());
    if (first.length() < 3 || first.charAt(0) == 'm' || !second.startsWith("m")) {
      return null;
    }

    var echoStem = ALPHABET.isVowel(first.charAt(0)) ? "m" + first : "m" + first.substring(1);
    if (!matchesEchoPrefix(second, echoStem) || isKnownLexiconWord(second, secondToken.getText())) {
      return null;
    }

    var firstAnalysis = morphology.analyze(firstToken);
    if (!firstAnalysis.isCorrect()) {
      return null;
    }

    var mergedResults = new LinkedHashSet<SingleAnalysis>();
    var singleEchoResults = new LinkedHashSet<SingleAnalysis>();
    String primaryLemma = null;

    for (var baseParse : firstAnalysis) {
      if (!isEligibleMRedupBase(baseParse)) {
        continue;
      }
      var baseItem = baseParse.getDictionaryItem();
      var attrs = sanitizeEchoAttributes(baseItem.attributes);

      var echoHead = new DictionaryItem(
          echoStem, echoStem, echoStem, baseItem.primaryPos, SecondaryPos.None, attrs);
      var echoParses = analyzer.analyzeWithCandidates(second, stemTransitions.generate(echoHead));
      if (echoParses.isEmpty()) {
        continue;
      }

      var fullLemma = baseItem.lemma + " " + echoStem;
      if (primaryLemma == null) {
        primaryLemma = fullLemma;
      }
      var fullRoot = baseItem.root + " " + echoStem;
      var fullItem = new DictionaryItem(
          fullLemma, fullRoot, fullRoot, baseItem.primaryPos, SecondaryPos.None, EnumSet.copyOf(attrs));
      for (var ep : echoParses) {
        singleEchoResults.add(ep);
        mergedResults.add(ep.copyFor(fullItem, first + " " + ep.getStem(), MweType.PRODUCTIVE_M_REDUP));
      }
    }

    if (mergedResults.isEmpty()) {
      return null;
    }
    var mergedWa = new WordAnalysis(
        firstToken.getText() + " " + secondToken.getText(),
        first + " " + second,
        List.copyOf(mergedResults));
    return new MRedupCandidate(primaryLemma, mergedWa, List.copyOf(singleEchoResults));
  }

  private boolean matchesEchoPrefix(String second, String echoStem) {
    if (second.length() < echoStem.length()) {
      return false;
    }
    var requiredPrefix = echoStem.substring(0, Math.max(2, echoStem.length() - 2));
    return ignoreDiacritics
        ? ALPHABET.startsWithIgnoreDiacritics(second, requiredPrefix)
        : second.startsWith(requiredPrefix);
  }

  private boolean isKnownLexiconWord(String normalizedSecond, String rawSecond) {
    boolean capitalized = !rawSecond.isEmpty() && Character.isUpperCase(rawSecond.charAt(0));
    for (var parse : analyzer.analyze(normalizedSecond)) {
      var sec = parse.getDictionaryItem().secondaryPos;
      if (capitalized || (sec != SecondaryPos.ProperNoun && sec != SecondaryPos.Abbreviation)) {
        return true;
      }
    }
    return false;
  }

  private static boolean isEligibleMRedupBase(SingleAnalysis parse) {
    var item = parse.getDictionaryItem();
    return !item.isUnknown()
        && !item.hasAttribute(RootAttribute.Runtime)
        && item.secondaryPos == SecondaryPos.None
        && (item.primaryPos == PrimaryPos.Noun || item.primaryPos == PrimaryPos.Adjective)
        && !parse.hasEnding();
  }

  private static EnumSet<RootAttribute> sanitizeEchoAttributes(EnumSet<RootAttribute> source) {
    var attrs = EnumSet.copyOf(source);
    attrs.remove(RootAttribute.CompoundP3sg);
    attrs.remove(RootAttribute.CompoundP3sgRoot);
    attrs.remove(RootAttribute.Dummy);
    attrs.add(RootAttribute.Runtime);
    return attrs;
  }

  private TrieNode buildTrie(
      MultiWordExpressionLexicon lexicon,
      RootLexicon mainLexicon,
      StemTransitions transitions) {
    var root = new TrieNode();
    for (var mwe : lexicon.getEntries()) {
      var node = root;
      for (var prefix : mwe.prefixTokens()) {
        node = node.children.computeIfAbsent(trieKey(prefix), k -> new TrieNode());
      }
      var locale = mwe.fullItem().hasAttribute(RootAttribute.LocaleEn)
          ? Locale.ENGLISH
          : Turkish.LOCALE;
      var headTransitions = buildHeadTransitions(mwe, mainLexicon, transitions);
      node.entries.add(new CompiledEntry(mwe, locale, headTransitions));
    }
    return root;
  }

  private static List<StemTransition> buildHeadTransitions(
      MultiWordExpression mwe, RootLexicon mainLexicon, StemTransitions transitions) {
    var list = new ArrayList<>(transitions.generate(mwe.headItem()));
    if (mwe.hasCompoundP3sg()) {
      list.addAll(transitions.generate(buildCompoundDummyHead(mwe, mainLexicon)));
    }
    return List.copyOf(list);
  }

  private static DictionaryItem buildCompoundDummyHead(
      MultiWordExpression mwe, RootLexicon mainLexicon) {
    var root = mwe.headRoot();
    var attrs = EnumSet.noneOf(RootAttribute.class);
    var refNoun = findBaseNoun(mainLexicon, root);
    if (refNoun != null) {
      attrs.addAll(refNoun.attributes);
    } else {
      MultiWordExpressionLexicon.inferHeadVoicing(root, PrimaryPos.Noun, SecondaryPos.None, attrs);
    }
    // Match TurkishDictionaryLoader: compound dummy roots only precede consonant-initial suffixes.
    attrs.remove(RootAttribute.Voicing);
    attrs.add(RootAttribute.CompoundP3sgRoot);
    attrs.add(RootAttribute.Dummy);

    var dummy = new DictionaryItem(root, root, root, PrimaryPos.Noun, SecondaryPos.None, attrs);
    dummy.setReferenceItem(mwe.headItem());
    return dummy;
  }

  private static DictionaryItem findBaseNoun(RootLexicon mainLexicon, String root) {
    if (mainLexicon == null || mainLexicon.isEmpty()) {
      return null;
    }
    return mainLexicon.getMatchingItems(root).stream()
        .filter(item -> !item.hasAttribute(RootAttribute.Dummy)
            && item.primaryPos == PrimaryPos.Noun
            && item.secondaryPos == SecondaryPos.None)
        .min(Comparator.comparingInt(item -> item.index))
        .orElse(null);
  }

  private TrieNode stepTrie(TrieNode node, String rawToken) {
    var trKey = trieKey(MultiWordExpressionLexicon.normalizeToken(rawToken, Turkish.LOCALE));
    var next = node.children.get(trKey);
    if (next == null) {
      var enKey = trieKey(MultiWordExpressionLexicon.normalizeToken(rawToken, Locale.ENGLISH));
      if (!enKey.equals(trKey)) {
        next = node.children.get(enKey);
      }
    }
    return next;
  }

  private String trieKey(String normalizedToken) {
    return ignoreDiacritics ? ALPHABET.toAscii(normalizedToken) : normalizedToken;
  }

  private static boolean isWordLike(Token token) {
    return switch (token.getType()) {
      case Word, WordWithSymbol, WordAlphanumerical -> true;
      default -> false;
    };
  }

  private static Locale displayLocaleFor(List<SingleAnalysis> analyses) {
    return analyses.getFirst().getDictionaryItem().hasAttribute(RootAttribute.LocaleEn)
        ? Locale.ENGLISH
        : Turkish.LOCALE;
  }

  private static String normalizeDisplay(String text, Locale locale) {
    return ALPHABET.normalizeCircumflex(TextUtil.normalizeApostrophes(text.toLowerCase(locale)));
  }
}
