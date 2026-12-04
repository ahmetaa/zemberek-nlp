package zemberek.ner;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import zemberek.core.turkish.PrimaryPos;
import zemberek.core.turkish.SecondaryPos;
import zemberek.core.turkish.Turkish;
import zemberek.morphology.TurkishMorphology;
import zemberek.morphology.analysis.SentenceAnalysis;
import zemberek.morphology.analysis.SentenceWordAnalysis;
import zemberek.morphology.analysis.SingleAnalysis;
import zemberek.morphology.analysis.WordAnalysis;
import zemberek.morphology.lexicon.DictionaryItem;
import zemberek.morphology.morphotactics.Morpheme;
import zemberek.morphology.morphotactics.TurkishMorphotactics;
import zemberek.tokenization.Token;
import zemberek.tokenization.TurkishTokenizer;

/**
 * Extracts deterministic lexical, orthographic, morphological, and lexicon-hint features for each
 * token in a Turkish sentence using {@link TurkishTokenizer} and {@link TurkishMorphology}.
 *
 * <p>Used identically during dataset alignment (for PyTorch training) and Java inference so there
 * is zero train/inference feature skew.
 */
public final class NerFeatureExtractor {

  /** Number of discrete orthographic word-shape IDs ({@code 0 .. 11}). */
  public static final int NUM_SHAPES = 12;

  /** Number of 4-bit lexicon-hint bitmask IDs ({@code 0 .. 15}). */
  public static final int NUM_LEX_HINTS = 16;

  // Orthographic shape IDs (12-way Turkish-aware casing/apostrophe/digit taxonomy)
  public static final int SHAPE_ALL_LOWER = 0;
  public static final int SHAPE_TITLE = 1;
  public static final int SHAPE_TITLE_APOS = 2;
  public static final int SHAPE_ALL_CAPS = 3;
  public static final int SHAPE_ALL_CAPS_APOS = 4;
  public static final int SHAPE_SINGLE_UPPER = 5;
  public static final int SHAPE_MIXED_CASE = 6;
  public static final int SHAPE_ALL_DIGITS = 7;
  public static final int SHAPE_ALNUM = 8;
  public static final int SHAPE_PUNCT = 9;
  public static final int SHAPE_SYMBOL_WEB = 10;
  public static final int SHAPE_OTHER = 11;

  // Lexicon hint bit flags (4-bit mask -> 0..15)
  public static final int HINT_APOSTROPHE = 1;
  public static final int HINT_KNOWN_PROPER = 2;
  public static final int HINT_KNOWN_ABBR = 4;
  public static final int HINT_UNKNOWN_OR_RUNTIME = 8;

  private final TurkishMorphology morphology;
  private final TurkishTokenizer tokenizer;

  /** Per-token feature bundle fed to {@link IdcnnCrfNerModel}. */
  public record NerTokenFeatures(
      Token token,
      String surface,
      String wordLower,
      String lemmaLower,
      int shapeId,
      String pos,
      String secPos,
      String caseTag,
      int lexHintId) {}

  public NerFeatureExtractor(TurkishMorphology morphology) {
    this(morphology, TurkishTokenizer.DEFAULT);
  }

  public NerFeatureExtractor(TurkishMorphology morphology, TurkishTokenizer tokenizer) {
    this.morphology = Objects.requireNonNull(morphology, "morphology");
    this.tokenizer = Objects.requireNonNull(tokenizer, "tokenizer");
  }

  /**
   * Tokenizes, morphologically analyzes, disambiguates, and extracts features for {@code sentence}.
   * Token offsets match character positions in {@code sentence}.
   */
  public List<NerTokenFeatures> extract(String sentence) {
    if (sentence == null || sentence.isBlank()) {
      return List.of();
    }
    List<Token> tokens = tokenizer.tokenize(sentence);
    if (tokens.isEmpty()) {
      return List.of();
    }
    List<WordAnalysis> wordAnalyses = new ArrayList<>(tokens.size());
    for (Token token : tokens) {
      wordAnalyses.add(morphology.analyze(token));
    }
    SentenceAnalysis analysis = morphology.disambiguate(sentence, wordAnalyses);
    return extractFromAnalysis(tokens, analysis);
  }

  /**
   * Extracts features for a pre-tokenized sequence of surface words (e.g. CoNLL / BIO benchmark
   * datasets), preserving exact 1-to-1 alignment with {@code words}.
   */
  public List<NerTokenFeatures> extractFromTokens(List<String> words) {
    if (words == null || words.isEmpty()) {
      return List.of();
    }
    List<Token> tokens = new ArrayList<>(words.size());
    List<WordAnalysis> wordAnalyses = new ArrayList<>(words.size());
    StringBuilder joined = new StringBuilder();
    int offset = 0;
    for (int i = 0; i < words.size(); i++) {
      String word = words.get(i);
      if (i > 0) {
        joined.append(' ');
        offset++;
      }
      int start = offset;
      int end = word.isEmpty() ? start - 1 : start + word.length() - 1;
      List<Token> subTokens = word.isEmpty() ? List.of() : tokenizer.tokenize(word);
      Token token;
      WordAnalysis wa;
      if (subTokens.size() == 1) {
        token = new Token(word, subTokens.get(0).type, start, end);
        wa = morphology.analyze(token);
      } else if (subTokens.size() > 1 && firstApostropheIndex(word) >= 0 && !word.contains(" ")) {
        token = new Token(word, Token.Type.WordAlphanumerical, start, end);
        wa = morphology.analyze(token);
      } else {
        token = new Token(word, Token.Type.Word, start, end);
        wa = new WordAnalysis(word, word, List.of());
      }
      tokens.add(token);
      wordAnalyses.add(wa);
      joined.append(word);
      offset += word.length();
    }
    SentenceAnalysis analysis = morphology.disambiguate(joined.toString(), wordAnalyses);
    return extractFromAnalysis(tokens, analysis);
  }

  /** Builds token feature bundles from precomputed tokens and morphological disambiguation. */
  public List<NerTokenFeatures> extractFromAnalysis(
      List<Token> tokens, SentenceAnalysis analysis) {
    List<SentenceWordAnalysis> wordAnalyses = analysis.getWordAnalyses();
    int n = Math.min(tokens.size(), wordAnalyses.size());
    List<NerTokenFeatures> result = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      Token token = tokens.get(i);
      SentenceWordAnalysis swa = wordAnalyses.get(i);
      result.add(buildTokenFeatures(token, swa));
    }
    return result;
  }

  private static NerTokenFeatures buildTokenFeatures(Token token, SentenceWordAnalysis swa) {
    String surface = token.content;
    String wordLower = surface.toLowerCase(Turkish.LOCALE);
    SingleAnalysis best = swa.getBestAnalysis();
    WordAnalysis all = swa.getWordAnalysis();

    String lemmaLower = extractLemmaLower(surface, wordLower, best);
    int shapeId = computeShapeId(surface, token.type);

    // Single allocation-free backward scan over the last inflectional group to extract both
    // PrimaryPos and nominal Case (avoids 2 MorphemeGroup + 2 SubList allocations per token).
    PrimaryPos lastPos = PrimaryPos.Unknown;
    String caseTag = "None";
    if (!best.isUnknown()) {
      List<SingleAnalysis.MorphemeData> morphemes = best.getMorphemeDataList();
      boolean foundCase = false;
      for (int i = morphemes.size() - 1; i >= 0; i--) {
        Morpheme m = morphemes.get(i).morpheme;
        if (m.pos != null && m.pos != PrimaryPos.Unknown) {
          lastPos = m.pos;
        }
        if (!foundCase) {
          if (m == TurkishMorphotactics.dat) {
            caseTag = "Dat";
            foundCase = true;
          } else if (m == TurkishMorphotactics.loc) {
            caseTag = "Loc";
            foundCase = true;
          } else if (m == TurkishMorphotactics.abl) {
            caseTag = "Abl";
            foundCase = true;
          } else if (m == TurkishMorphotactics.gen) {
            caseTag = "Gen";
            foundCase = true;
          } else if (m == TurkishMorphotactics.acc) {
            caseTag = "Acc";
            foundCase = true;
          } else if (m == TurkishMorphotactics.ins) {
            caseTag = "Ins";
            foundCase = true;
          } else if (m == TurkishMorphotactics.equ) {
            caseTag = "Equ";
            foundCase = true;
          }
        }
        if (m.derivational) {
          break;
        }
      }
      if (!foundCase && (lastPos == PrimaryPos.Noun || lastPos == PrimaryPos.Pronoun)) {
        caseTag = "Nom";
      }
    }

    String pos = lastPos.shortForm;
    String secPos = best.getDictionaryItem().secondaryPos.shortForm;
    int lexHintId = computeLexHintId(surface, best, all);

    return new NerTokenFeatures(
        token, surface, wordLower, lemmaLower, shapeId, pos, secPos, caseTag, lexHintId);
  }

  private static String extractLemmaLower(String surface, String wordLower, SingleAnalysis best) {
    DictionaryItem item = best.getDictionaryItem();
    if (!best.isUnknown() && item != null && item.lemma != null && !item.lemma.equals("UNK")) {
      return item.lemma.toLowerCase(Turkish.LOCALE);
    }
    int apos = firstApostropheIndex(surface);
    if (apos > 0) {
      return surface.substring(0, apos).toLowerCase(Turkish.LOCALE);
    }
    return wordLower;
  }

  private static int computeLexHintId(String surface, SingleAnalysis best, WordAnalysis all) {
    int mask = 0;
    if (firstApostropheIndex(surface) > 0) {
      mask |= HINT_APOSTROPHE;
    }
    if (all != null) {
      for (SingleAnalysis candidate : all.getAnalysisResults()) {
        if (!candidate.isUnknown() && !candidate.isRuntime()) {
          SecondaryPos sp = candidate.getDictionaryItem().secondaryPos;
          if (sp == SecondaryPos.ProperNoun) {
            mask |= HINT_KNOWN_PROPER;
          } else if (sp == SecondaryPos.Abbreviation || sp == SecondaryPos.RegularAbbreviation) {
            mask |= HINT_KNOWN_ABBR;
          }
        }
      }
    }
    if (best.isUnknown() || best.isRuntime()) {
      mask |= HINT_UNKNOWN_OR_RUNTIME;
    }
    return mask;
  }

  /**
   * Computes a 12-way Turkish-aware orthographic shape ID. Exposed as package-private/public static
   * so tests and alignment utilities can inspect it directly.
   */
  public static int computeShapeId(String surface, Token.Type tokenType) {
    if (surface == null || surface.isEmpty()) {
      return SHAPE_OTHER;
    }
    if (tokenType == Token.Type.URL
        || tokenType == Token.Type.Email
        || tokenType == Token.Type.HashTag
        || tokenType == Token.Type.Mention
        || tokenType == Token.Type.PercentNumeral) {
      return SHAPE_SYMBOL_WEB;
    }
    if (tokenType == Token.Type.Punctuation) {
      return SHAPE_PUNCT;
    }
    if (surface.contains("://")
        || surface.indexOf('@') >= 0
        || surface.indexOf('%') >= 0
        || surface.indexOf('₺') >= 0
        || surface.indexOf('$') >= 0
        || surface.indexOf('€') >= 0
        || surface.indexOf('£') >= 0) {
      return SHAPE_SYMBOL_WEB;
    }

    int aposIdx = firstApostropheIndex(surface);
    boolean hasApos = aposIdx > 0 && aposIdx < surface.length() - 1;
    // Check stem before apostrophe for casing (so "TBMM'de" is ALL_CAPS_APOS, "Ankara'da" is TITLE_APOS)
    String stem = hasApos ? surface.substring(0, aposIdx) : surface;

    int letters = 0;
    int upper = 0;
    int lower = 0;
    int digits = 0;
    int punct = 0;
    for (int i = 0; i < stem.length(); i++) {
      char c = stem.charAt(i);
      if (Character.isLetter(c)) {
        letters++;
        if (Character.isUpperCase(c)) {
          upper++;
        } else if (Character.isLowerCase(c)) {
          lower++;
        }
      } else if (Character.isDigit(c)) {
        digits++;
      } else if (!Character.isWhitespace(c)) {
        punct++;
      }
    }

    if (letters == 0 && digits > 0) {
      return SHAPE_ALL_DIGITS;
    }
    if (letters == 0 && digits == 0) {
      return punct > 0 ? SHAPE_PUNCT : SHAPE_OTHER;
    }
    if (letters > 0 && digits > 0) {
      return SHAPE_ALNUM;
    }

    // letters > 0 && digits == 0
    if (upper == 0) {
      return SHAPE_ALL_LOWER;
    }
    if (lower == 0) {
      if (letters == 1 && !hasApos) {
        return SHAPE_SINGLE_UPPER;
      }
      return hasApos ? SHAPE_ALL_CAPS_APOS : SHAPE_ALL_CAPS;
    }
    if (Character.isUpperCase(stem.charAt(0)) && upper == 1) {
      return hasApos ? SHAPE_TITLE_APOS : SHAPE_TITLE;
    }
    return SHAPE_MIXED_CASE;
  }

  static int firstApostropheIndex(String s) {
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '\'' || c == '’' || c == '‘') {
        return i;
      }
    }
    return -1;
  }
}
