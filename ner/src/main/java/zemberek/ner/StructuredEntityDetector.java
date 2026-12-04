package zemberek.ner;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import zemberek.core.turkish.Turkish;
import zemberek.tokenization.Token;

/**
 * Deterministic structured entity detector for Turkish sentences covering {@code URL},
 * {@code EMAIL}, {@code TIME}, {@code DATE}, {@code PERCENT}, and {@code MONEY}.
 *
 * <p>Designed as the precision companion layer to {@link IdcnnCrfNerModel}: structured entities are
 * detected directly from {@link Token} types and Turkish numeric/calendar/currency patterns and
 * merged conservatively with neural semantic spans via {@link #mergeEntities(List, List)}.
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

  private static final Pattern DAY_PATTERN = Pattern.compile("^(?:[1-9]|[12][0-9]|3[01])$");
  private static final Pattern YEAR_PATTERN = Pattern.compile("^(?:1[0-9]{3}|2[0-9]{3})$");
  private static final Pattern NUMBER_CORE =
      Pattern.compile("^[0-9]+(?:[.,][0-9]+)*$");
  private static final Pattern PREFIX_CURRENCY_NUM =
      Pattern.compile("^(?:₺|\\$|€|£|¥)[0-9]+(?:[.,][0-9]+)*(?:['’][a-zA-ZçğıöşüÇĞİÖŞÜ]+)?$");
  private static final Pattern SUFFIX_CURRENCY_NUM =
      Pattern.compile("^[0-9]+(?:[.,][0-9]+)*(?:₺|\\$|€|£|¥|TL|USD|EUR|GBP|TRY)$");
  private static final Pattern PERCENT_PREFIX_WORD =
      Pattern.compile("^(?:yüzde|binde)$");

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
      String text = tok.content;
      String lower = text.toLowerCase(Turkish.LOCALE);
      String stemLower = stripApostropheSuffix(lower);

      // 1. URL / EMAIL
      if (tok.type == Token.Type.URL) {
        spans.add(makeSpan(sentenceText, tokens, TYPE_URL, i, i + 1));
        i++;
        continue;
      }
      if (tok.type == Token.Type.Email) {
        spans.add(makeSpan(sentenceText, tokens, TYPE_EMAIL, i, i + 1));
        i++;
        continue;
      }

      // 2. TIME
      if (tok.type == Token.Type.Time) {
        spans.add(makeSpan(sentenceText, tokens, TYPE_TIME, i, i + 1));
        i++;
        continue;
      }

      // 3. Single-token numeric DATE (e.g. 29.05.1453, 15/03/2026)
      if (tok.type == Token.Type.Date) {
        spans.add(makeSpan(sentenceText, tokens, TYPE_DATE, i, i + 1));
        i++;
        continue;
      }

      // 4. PERCENT: %25, %12,5, or "yüzde 25" / "binde 5"
      if (tok.type == Token.Type.PercentNumeral) {
        spans.add(makeSpan(sentenceText, tokens, TYPE_PERCENT, i, i + 1));
        i++;
        continue;
      }
      if (PERCENT_PREFIX_WORD.matcher(lower).matches()
          && i + 1 < n
          && isNumberLike(tokens.get(i + 1))) {
        spans.add(makeSpan(sentenceText, tokens, TYPE_PERCENT, i, i + 2));
        i += 2;
        continue;
      }

      // 5. MONEY attached to a single token: $100, ₺250, 500€, 100TL (plus optional magnitude)
      if (PREFIX_CURRENCY_NUM.matcher(text).matches()
          || SUFFIX_CURRENCY_NUM.matcher(text).matches()) {
        int end = i + 1;
        if (end < n && isMagnitudeWord(tokens.get(end).content)) {
          end++;
        }
        spans.add(makeSpan(sentenceText, tokens, TYPE_MONEY, i, end));
        i = end;
        continue;
      }

      // 6. MONEY with separate prefix currency token: "$ 100", "TL 500", "USD 1.2 milyon"
      if (CURRENCY_PREFIXES.contains(lower) && i + 1 < n && isNumberLike(tokens.get(i + 1))) {
        int end = i + 2;
        if (end < n && isMagnitudeWord(tokens.get(end).content)) {
          end++;
        }
        spans.add(makeSpan(sentenceText, tokens, TYPE_MONEY, i, end));
        i = end;
        continue;
      }

      // 7. Multi-token Turkish DATE starting with day: "29 Mayıs", "29 Mayıs 1453", "3 Aralık 2026'da"
      if (isDayNumber(stemLower)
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

      // 8. Multi-token Turkish DATE starting with month + year: "Mayıs 2026", "Ekim 1923'te"
      if (isTurkishMonth(text)
          && i + 1 < n
          && isYearNumber(stripApostropheSuffix(tokens.get(i + 1).content))) {
        spans.add(makeSpan(sentenceText, tokens, TYPE_DATE, i, i + 2));
        i += 2;
        continue;
      }

      // 9. MONEY starting with number: "250 TL", "1,5 milyar dolar", "100 lira", "50 bin avro"
      if (isNumberLike(tok)) {
        int look = i + 1;
        while (look < n && isMagnitudeWord(tokens.get(look).content)) {
          look++;
        }
        if (look < n && isCurrencyUnit(tokens.get(look).content)) {
          int end = look + 1;
          // Handle "100 Türk lirası" / "50 Amerikan doları" not needed here; check simple unit match
          spans.add(makeSpan(sentenceText, tokens, TYPE_MONEY, i, end));
          i = end;
          continue;
        }
        // Handle "<num> [mag] Türk lirası" or "<num> [mag] Amerikan doları"
        if (look + 1 < n
            && isCurrencyModifier(tokens.get(look).content)
            && isCurrencyUnit(tokens.get(look + 1).content)) {
          spans.add(makeSpan(sentenceText, tokens, TYPE_MONEY, i, look + 2));
          i = look + 2;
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
   *   <li>Non-overlapping structured spans are always included alongside neural spans.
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
      boolean isUrlOrEmail = TYPE_URL.equals(s.type()) || TYPE_EMAIL.equals(s.type());
      boolean blockedByNeural = false;

      for (EntitySpan n : keptNeural) {
        if (!s.overlapsTokens(n)) {
          continue;
        }
        if (isUrlOrEmail && n.tokenCount() == 1) {
          // URL / EMAIL beats single-token neural misclassifications
          continue;
        }
        // Preserve multi-token or strictly longer neural semantic entities (e.g. "29 Mayıs Üniversitesi")
        if (n.tokenCount() > 1 || n.tokenCount() >= s.tokenCount()) {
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

  private static boolean isNumberLike(Token tok) {
    if (tok.type == Token.Type.Number) {
      return true;
    }
    String stem = stripApostropheSuffix(tok.content);
    return NUMBER_CORE.matcher(stem).matches();
  }

  private static boolean isDayNumber(String stem) {
    return DAY_PATTERN.matcher(stem).matches();
  }

  private static boolean isYearNumber(String stem) {
    return YEAR_PATTERN.matcher(stem).matches();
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
    Token first = tokens.get(tokenStart);
    Token last = tokens.get(tokenEnd - 1);
    int charStart = Math.max(0, first.start);
    int charEnd = last.end + 1;
    String text;
    if (sentenceText != null && charStart <= charEnd && charEnd <= sentenceText.length()) {
      text = sentenceText.substring(charStart, charEnd);
    } else {
      StringBuilder sb = new StringBuilder();
      for (int i = tokenStart; i < tokenEnd; i++) {
        if (i > tokenStart) {
          sb.append(' ');
        }
        sb.append(tokens.get(i).content);
      }
      text = sb.toString();
      charEnd = charStart + text.length();
    }
    return new EntitySpan(type, text, charStart, charEnd, tokenStart, tokenEnd, 1.0f, true);
  }
}
