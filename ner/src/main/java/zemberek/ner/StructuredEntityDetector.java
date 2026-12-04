package zemberek.ner;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import zemberek.core.turkish.Turkish;
import zemberek.tokenization.Token;

/**
 * Deterministic structured entity detector for Turkish sentences covering {@code URL},
 * {@code EMAIL}, {@code TIME}, {@code DATE}, {@code PERCENT}, and {@code MONEY}.
 *
 * <p>Uses zero-regex character scanning and token-type fast paths as the precision companion layer
 * to {@link IdcnnCrfNerModel}, merging conservatively with neural semantic spans via
 * {@link #mergeEntities(List, List)}.
 */
public final class StructuredEntityDetector {

  public static final String TYPE_URL = "URL";
  public static final String TYPE_EMAIL = "EMAIL";
  public static final String TYPE_TIME = "TIME";
  public static final String TYPE_DATE = "DATE";
  public static final String TYPE_PERCENT = "PERCENT";
  public static final String TYPE_MONEY = "MONEY";

  private static final Set<String> TURKISH_MONTHS = Set.of(
      "ocak", "şubat", "mart", "nisan", "mayıs", "haziran",
      "temmuz", "ağustos", "eylül", "ekim", "kasım", "aralık");

  private static final Set<String> MAGNITUDE_WORDS = Set.of(
      "bin", "milyon", "milyar", "trilyon", "katrilyon");

  private static final Set<String> CURRENCY_UNITS = Set.of(
      "tl", "try", "lira", "lirası", "liralık", "kuruş", "kuruşluk",
      "dolar", "doları", "dolarlık", "usd",
      "euro", "eurosu", "euroluk", "avro", "avrosu", "avroluk", "eur",
      "sterlin", "sterlini", "sterlinlik", "pound", "gbp",
      "yen", "frangı", "frank", "ruble", "yuan", "riyal",
      "₺", "$", "€", "£", "¥");

  private static final Set<String> CURRENCY_PREFIXES = Set.of(
      "₺", "$", "€", "£", "¥", "tl", "try", "usd", "eur", "gbp");

  private static final Set<String> ATTACHED_CURRENCY_SUFFIXES = Set.of(
      "₺", "$", "€", "£", "¥", "tl", "usd", "eur", "gbp", "try");

  public StructuredEntityDetector() {}

  /** Detects all structured entities in a tokenized sentence. */
  public List<EntitySpan> detect(String sentenceText, List<Token> tokens) {
    if (tokens == null || tokens.isEmpty()) {
      return List.of();
    }
    List<EntitySpan> spans = new ArrayList<>();
    int n = tokens.size();
    int i = 0;

    while (i < n) {
      Token tok = tokens.get(i);
      Token.Type type = tok.type;

      // Fast path for direct lexer-classified token types (avoids toLowerCase on common tokens)
      if (type == Token.Type.URL) {
        spans.add(makeSpan(sentenceText, tokens, TYPE_URL, i, i + 1));
        i++;
        continue;
      }
      if (type == Token.Type.Email) {
        spans.add(makeSpan(sentenceText, tokens, TYPE_EMAIL, i, i + 1));
        i++;
        continue;
      }
      if (type == Token.Type.Time) {
        spans.add(makeSpan(sentenceText, tokens, TYPE_TIME, i, i + 1));
        i++;
        continue;
      }
      if (type == Token.Type.Date) {
        spans.add(makeSpan(sentenceText, tokens, TYPE_DATE, i, i + 1));
        i++;
        continue;
      }
      if (type == Token.Type.PercentNumeral) {
        spans.add(makeSpan(sentenceText, tokens, TYPE_PERCENT, i, i + 1));
        i++;
        continue;
      }

      String text = tok.content;
      if (text.isEmpty()) {
        i++;
        continue;
      }

      // Handle spaced percent "% 25", "% 2,4" and symbol currency prefixes "$ 100", "₺ 250"
      // before skipping remaining punctuation.
      if (text.length() == 1) {
        char ch = text.charAt(0);
        if (ch == '%' && i + 1 < n && isNumberLike(tokens.get(i + 1))) {
          spans.add(makeSpan(sentenceText, tokens, TYPE_PERCENT, i, i + 2));
          i += 2;
          continue;
        }
        if (isCurrencySymbol(ch) && i + 1 < n && isNumberLike(tokens.get(i + 1))) {
          int end = i + 2;
          if (end < n && isMagnitudeWord(tokens.get(end).content)) {
            end++;
          }
          spans.add(makeSpan(sentenceText, tokens, TYPE_MONEY, i, end));
          i = end;
          continue;
        }
        if (type == Token.Type.Punctuation) {
          i++;
          continue;
        }
      } else if (type == Token.Type.Punctuation) {
        i++;
        continue;
      }

      char c0 = text.charAt(0);

      // Tokens starting with a digit or currency symbol: attached currency, day-month-year, or
      // number + [magnitude] + currency.
      if (isAsciiDigit(c0) || isCurrencySymbol(c0)) {
        // 1) Attached currency token: "$100", "₺250'lik", "100TL'lik", "500€'ya", "250tl"
        if (isAttachedCurrencyToken(text)) {
          int end = i + 1;
          if (end < n && isMagnitudeWord(tokens.get(end).content)) {
            end++;
          }
          spans.add(makeSpan(sentenceText, tokens, TYPE_MONEY, i, end));
          i = end;
          continue;
        }

        // 2) Multi-token Turkish DATE starting with day: "29 Mayıs", "29 Mayıs 1453", "3 Aralık 2026'da"
        String stem = stripApostropheSuffix(text);
        if (isDayNumber(stem)
            && i + 1 < n
            && isTurkishMonth(tokens.get(i + 1).content)) {
          int end = i + 2;
          if (end < n && isYearNumber(stripApostropheSuffix(tokens.get(end).content))) {
            end++;
          }
          spans.add(makeSpan(sentenceText, tokens, TYPE_DATE, i, end));
          i = end;
          continue;
        }

        // 3) MONEY starting with number: "250 TL", "1,5 milyar dolar", "100 Türk lirası"
        if (type == Token.Type.Number || isNumberCore(stem)) {
          int look = i + 1;
          while (look < n && isMagnitudeWord(tokens.get(look).content)) {
            look++;
          }
          if (look < n && isCurrencyUnit(tokens.get(look).content)) {
            spans.add(makeSpan(sentenceText, tokens, TYPE_MONEY, i, look + 1));
            i = look + 1;
            continue;
          }
          if (look + 1 < n
              && isCurrencyModifier(tokens.get(look).content)
              && isCurrencyUnit(tokens.get(look + 1).content)) {
            spans.add(makeSpan(sentenceText, tokens, TYPE_MONEY, i, look + 2));
            i = look + 2;
            continue;
          }
        }
        i++;
        continue;
      }

      // Word tokens: only lowercase when next token can actually complete a pattern
      // ("yüzde/binde <num>", "TL/USD <num>", "<Month> <year>")
      if (i + 1 < n) {
        String lower = text.toLowerCase(Turkish.LOCALE);

        // "yüzde 25", "binde 5"
        if ((lower.equals("yüzde") || lower.equals("binde"))
            && isNumberLike(tokens.get(i + 1))) {
          spans.add(makeSpan(sentenceText, tokens, TYPE_PERCENT, i, i + 2));
          i += 2;
          continue;
        }

        // "TL 500", "USD 1.2 milyon", "EUR 50"
        if (lower.length() <= 3
            && CURRENCY_PREFIXES.contains(lower)
            && isNumberLike(tokens.get(i + 1))) {
          int end = i + 2;
          if (end < n && isMagnitudeWord(tokens.get(end).content)) {
            end++;
          }
          spans.add(makeSpan(sentenceText, tokens, TYPE_MONEY, i, end));
          i = end;
          continue;
        }

        // "<Month> <year>": "Mayıs 2026", "Ekim 1923'te"
        String stemLower = stripApostropheSuffix(lower);
        if (TURKISH_MONTHS.contains(stemLower)
            && isYearNumber(stripApostropheSuffix(tokens.get(i + 1).content))) {
          spans.add(makeSpan(sentenceText, tokens, TYPE_DATE, i, i + 2));
          i += 2;
          continue;
        }
      }

      i++;
    }

    return spans;
  }

  /**
   * Merges neural semantic entities with deterministic structured entities.
   *
   * <p>Conflict resolution rules:
   * <ul>
   *   <li>{@code URL} and {@code EMAIL} always win over single-token neural predictions.
   *   <li>Multi-token neural semantic spans (e.g. {@code [ORG 29 Mayıs Üniversitesi]},
   *       {@code [LOC 19 Mayıs Stadyumu]}) take priority over overlapping structured spans (such as
   *       {@code [DATE 29 Mayıs]}) so named organizations/places/events are never clobbered.
   *   <li>Deterministic structured spans (single- or multi-token) win over single-token neural
   *       predictions (e.g. {@code [DATE 15.03.2026]}, {@code [TIME 14.30'da]}, {@code [PERCENT %25]},
   *       {@code [MONEY 100TL]}) and are always included when non-overlapping.
   * </ul>
   */
  public static List<EntitySpan> mergeEntities(
      List<EntitySpan> neural, List<EntitySpan> structured) {
    if (structured == null || structured.isEmpty()) {
      return neural == null ? List.of() : List.copyOf(neural);
    }
    if (neural == null || neural.isEmpty()) {
      return List.copyOf(structured);
    }

    List<EntitySpan> keptNeural = new ArrayList<>(neural);
    List<EntitySpan> acceptedStructured = new ArrayList<>();

    for (EntitySpan s : structured) {
      boolean blockedByNeural = false;

      for (EntitySpan n : keptNeural) {
        if (!s.overlapsTokens(n)) {
          continue;
        }
        // Preserve multi-token neural semantic entities (e.g. "29 Mayıs Üniversitesi"),
        // while letting deterministic structured spans beat single-token neural predictions.
        if (n.tokenCount() > 1) {
          blockedByNeural = true;
          break;
        }
      }

      if (!blockedByNeural) {
        keptNeural.removeIf(n -> s.overlapsTokens(n));
        acceptedStructured.add(s);
      }
    }

    List<EntitySpan> merged = new ArrayList<>(keptNeural.size() + acceptedStructured.size());
    merged.addAll(keptNeural);
    merged.addAll(acceptedStructured);
    merged.sort(Comparator.comparingInt(EntitySpan::tokenStart).thenComparingInt(EntitySpan::charStart));
    return merged;
  }

  private static boolean isAsciiDigit(char c) {
    return c >= '0' && c <= '9';
  }

  private static boolean isCurrencySymbol(char c) {
    return c == '₺' || c == '$' || c == '€' || c == '£' || c == '¥';
  }

  private static boolean isNumberLike(Token tok) {
    if (tok.type == Token.Type.Number) {
      return true;
    }
    return isNumberCore(stripApostropheSuffix(tok.content));
  }

  /** Matches {@code ^[0-9]+(?:[.,][0-9]+)*$} without regex allocations. */
  private static boolean isNumberCore(String s) {
    int len = s.length();
    if (len == 0 || !isAsciiDigit(s.charAt(0)) || !isAsciiDigit(s.charAt(len - 1))) {
      return false;
    }
    boolean prevSep = false;
    for (int i = 1; i < len - 1; i++) {
      char c = s.charAt(i);
      if (isAsciiDigit(c)) {
        prevSep = false;
      } else if ((c == '.' || c == ',') && !prevSep) {
        prevSep = true;
      } else {
        return false;
      }
    }
    return true;
  }

  /** Matches day numbers {@code 1..31} without regex allocations. */
  private static boolean isDayNumber(String s) {
    int len = s.length();
    if (len == 1) {
      char c0 = s.charAt(0);
      return c0 >= '1' && c0 <= '9';
    }
    if (len == 2) {
      char c0 = s.charAt(0);
      char c1 = s.charAt(1);
      if (!isAsciiDigit(c1)) {
        return false;
      }
      return c0 == '1' || c0 == '2' || (c0 == '3' && (c1 == '0' || c1 == '1'));
    }
    return false;
  }

  /** Matches 4-digit years {@code 1000..2999} without regex allocations. */
  private static boolean isYearNumber(String s) {
    if (s.length() != 4) {
      return false;
    }
    char c0 = s.charAt(0);
    return (c0 == '1' || c0 == '2')
        && isAsciiDigit(s.charAt(1))
        && isAsciiDigit(s.charAt(2))
        && isAsciiDigit(s.charAt(3));
  }

  /**
   * Matches attached currency tokens with optional apostrophe suffix:
   * {@code $100}, {@code ₺250'lik}, {@code 500€'ya}, {@code 100TL'lik}, {@code 250tl}.
   */
  private static boolean isAttachedCurrencyToken(String text) {
    String stem = stripApostropheSuffix(text);
    int len = stem.length();
    if (len < 2) {
      return false;
    }
    // Prefix currency symbol: $100, ₺250, €12,5
    if (isCurrencySymbol(stem.charAt(0))) {
      return isNumberCore(stem.substring(1));
    }
    // Suffix currency symbol or code: 500€, 100TL, 250tl, 100USD
    if (!isAsciiDigit(stem.charAt(0))) {
      return false;
    }
    int numEnd = 0;
    while (numEnd < len) {
      char c = stem.charAt(numEnd);
      if (isAsciiDigit(c) || c == '.' || c == ',') {
        numEnd++;
      } else {
        break;
      }
    }
    if (numEnd == 0 || numEnd == len) {
      return false;
    }
    if (!isNumberCore(stem.substring(0, numEnd))) {
      return false;
    }
    String suffix = stem.substring(numEnd).toLowerCase(Turkish.LOCALE);
    return ATTACHED_CURRENCY_SUFFIXES.contains(suffix);
  }

  private static boolean isTurkishMonth(String surface) {
    String lower = stripApostropheSuffix(surface.toLowerCase(Turkish.LOCALE));
    return TURKISH_MONTHS.contains(lower);
  }

  private static boolean isMagnitudeWord(String surface) {
    String lower = stripApostropheSuffix(surface.toLowerCase(Turkish.LOCALE));
    return MAGNITUDE_WORDS.contains(lower);
  }

  private static boolean isCurrencyUnit(String surface) {
    String lower = stripApostropheSuffix(surface.toLowerCase(Turkish.LOCALE));
    if (CURRENCY_UNITS.contains(lower)) {
      return true;
    }
    // Inflected Turkish currency forms (e.g. "dolara", "liralık", "lirasını", "euroyu", "sterline")
    return lower.startsWith("lira")
        || lower.startsWith("dolar")
        || lower.startsWith("euro")
        || lower.startsWith("avro")
        || lower.startsWith("sterlin")
        || lower.startsWith("kuruş");
  }

  private static boolean isCurrencyModifier(String surface) {
    String lower = stripApostropheSuffix(surface.toLowerCase(Turkish.LOCALE));
    return lower.equals("türk") || lower.equals("amerikan") || lower.equals("abd")
        || lower.equals("ingiliz") || lower.equals("japon") || lower.equals("isviçre");
  }

  private static String stripApostropheSuffix(String s) {
    int idx = NerFeatureExtractor.firstApostropheIndex(s);
    return idx > 0 ? s.substring(0, idx) : s;
  }

  private static EntitySpan makeSpan(
      String sentenceText, List<Token> tokens, String type, int tokenStart, int tokenEnd) {
    return EntitySpan.fromTokens(sentenceText, tokens, type, tokenStart, tokenEnd, 1.0f, true);
  }
}
