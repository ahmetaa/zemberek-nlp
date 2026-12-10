package zemberek.morphology.analysis.mwe;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import zemberek.core.text.TextIO;
import zemberek.core.turkish.PrimaryPos;
import zemberek.core.turkish.RootAttribute;
import zemberek.core.turkish.SecondaryPos;
import zemberek.core.turkish.Turkish;
import zemberek.core.turkish.TurkishAlphabet;
import zemberek.morphology.lexicon.DictionaryItem;
import zemberek.morphology.lexicon.LexiconException;

/**
 * Immutable lexicon of {@link MultiWordExpression} entries parsed from {@code mwe.dict} syntax.
 */
public final class MultiWordExpressionLexicon {

  public static final String DEFAULT_MWE_RESOURCE = "tr/mwe.dict";

  private static final TurkishAlphabet ALPHABET = TurkishAlphabet.INSTANCE;
  private static final Pattern WHITESPACE = Pattern.compile("\\s+");

  private static final class DefaultHolder {
    static final MultiWordExpressionLexicon INSTANCE = loadDefault();

    private static MultiWordExpressionLexicon loadDefault() {
      try {
        return loadFromResource(DEFAULT_MWE_RESOURCE);
      } catch (IOException e) {
        throw new IllegalStateException("Cannot load default MWE dictionary: " + DEFAULT_MWE_RESOURCE, e);
      }
    }
  }

  private final List<MultiWordExpression> entries;
  private final int maxTokenCount;

  private MultiWordExpressionLexicon(List<MultiWordExpression> entries) {
    this.entries = List.copyOf(entries);
    this.maxTokenCount = this.entries.stream()
        .mapToInt(MultiWordExpression::tokenCount)
        .max()
        .orElse(0);
  }

  public static MultiWordExpressionLexicon getDefault() {
    return DefaultHolder.INSTANCE;
  }

  public static MultiWordExpressionLexicon loadFromResource(String resourcePath) throws IOException {
    return fromLines(TextIO.loadLinesFromResource(resourcePath, "##"));
  }

  public static MultiWordExpressionLexicon loadFromFile(Path path) throws IOException {
    return fromLines(Files.readAllLines(path, StandardCharsets.UTF_8));
  }

  public static MultiWordExpressionLexicon fromLines(String... lines) {
    return fromLines(Arrays.asList(lines));
  }

  public static MultiWordExpressionLexicon fromLines(Iterable<String> lines) {
    return builder().addLines(lines).build();
  }

  public static Builder builder() {
    return new Builder();
  }

  public List<MultiWordExpression> getEntries() {
    return entries;
  }

  public int size() {
    return entries.size();
  }

  public boolean isEmpty() {
    return entries.isEmpty();
  }

  public int getMaxTokenCount() {
    return maxTokenCount;
  }

  public static String normalizeToken(String token) {
    return normalizeToken(token, Turkish.LOCALE);
  }

  public static String normalizeToken(String token, Locale locale) {
    return ALPHABET.normalizeCircumflex(token.toLowerCase(locale));
  }

  public static final class Builder {
    private final List<MultiWordExpression> entries = new ArrayList<>();

    public Builder addDefault() {
      entries.addAll(getDefault().entries);
      return this;
    }

    public Builder addFromResource(String resourcePath) throws IOException {
      return addLines(TextIO.loadLinesFromResource(resourcePath, "##"));
    }

    public Builder addFromFile(Path path) throws IOException {
      return addLines(Files.readAllLines(path, StandardCharsets.UTF_8));
    }

    public Builder addLines(String... lines) {
      return addLines(Arrays.asList(lines));
    }

    public Builder addLines(Iterable<String> lines) {
      for (var raw : lines) {
        if (raw == null) {
          continue;
        }
        var line = raw.trim();
        if (!line.isEmpty() && !line.startsWith("##")) {
          entries.add(parseLine(line));
        }
      }
      return this;
    }

    public Builder addEntry(MultiWordExpression entry) {
      entries.add(Objects.requireNonNull(entry, "entry"));
      return this;
    }

    public MultiWordExpressionLexicon build() {
      return new MultiWordExpressionLexicon(entries);
    }
  }

  private record ParsedLine(List<String> tokens, Map<String, String> metadata) {}

  private record PosSpec(PrimaryPos primary, SecondaryPos secondary) {}

  static MultiWordExpression parseLine(String line) {
    var parsed = splitLemmaAndMetadata(line);
    var rawTokens = parsed.tokens();
    var meta = parsed.metadata();

    var pos = parsePos(meta.get("p"), rawTokens.getFirst(), line);
    var attributes = parseAttributes(meta.get("a"), line);
    var type = parseType(meta.get("mwe"), pos.secondary(), line);
    var prons = meta.containsKey("pr") ? splitCsv(meta.get("pr")) : List.<String>of();

    var locale = attributes.contains(RootAttribute.LocaleEn) ? Locale.ENGLISH : Turkish.LOCALE;
    var prefixTokens = rawTokens.subList(0, rawTokens.size() - 1).stream()
        .map(t -> normalizeToken(t, locale))
        .toList();
    var normalizedPrefix = String.join(" ", prefixTokens);

    var headLemma = rawTokens.getLast();
    var headRootNorm = normalizeToken(headLemma, locale);
    var compoundHeadRoot = meta.containsKey("headroot")
        ? normalizeToken(meta.get("headroot"), locale)
        : null;

    inferHeadVoicing(headRootNorm, pos.primary(), pos.secondary(), attributes);

    var primaryPron = prons.isEmpty() ? headRootNorm : prons.getFirst();
    var altProns = prons.size() > 1 ? prons.subList(1, prons.size()) : List.<String>of();
    var canonicalLemma = String.join(" ", rawTokens);

    var fullItem = new DictionaryItem(
        canonicalLemma,
        normalizedPrefix + " " + headRootNorm,
        normalizedPrefix + " " + primaryPron,
        pos.primary(),
        pos.secondary(),
        EnumSet.copyOf(attributes),
        0,
        altProns);

    // ProperNouns with CompoundP3sg or ImplicitPlural use Noun,None internally so
    // NominalMorphotactics routes them through noun_S, while fullItem keeps ProperNoun.
    var headSecondaryPos =
        (pos.primary() == PrimaryPos.Noun
            && pos.secondary() == SecondaryPos.ProperNoun
            && (attributes.contains(RootAttribute.CompoundP3sg)
                || attributes.contains(RootAttribute.ImplicitPlural)))
        ? SecondaryPos.None
        : pos.secondary();

    var headItem = new DictionaryItem(
        headLemma,
        headRootNorm,
        primaryPron,
        pos.primary(),
        headSecondaryPos,
        EnumSet.copyOf(attributes),
        0,
        altProns);

    return new MultiWordExpression(
        canonicalLemma, prefixTokens, normalizedPrefix, compoundHeadRoot, type, fullItem, headItem);
  }

  private static ParsedLine splitLemmaAndMetadata(String line) {
    int open = line.indexOf('[');
    String lemmaPart;
    String metaPart = "";
    if (open >= 0) {
      int close = line.lastIndexOf(']');
      if (close <= open) {
        throw new LexiconException("Malformed MWE metadata brackets in line: " + line);
      }
      lemmaPart = line.substring(0, open).trim();
      metaPart = line.substring(open + 1, close).trim();
    } else {
      lemmaPart = line.trim();
    }

    var tokens = Arrays.asList(WHITESPACE.split(lemmaPart));
    if (tokens.size() < 2 || tokens.getFirst().isEmpty()) {
      throw new LexiconException("MWE entry requires at least 2 tokens: " + line);
    }

    var meta = new HashMap<String, String>();
    if (!metaPart.isEmpty()) {
      for (var entry : metaPart.split(";")) {
        var chunk = entry.trim();
        if (chunk.isEmpty()) {
          continue;
        }
        int colon = chunk.indexOf(':');
        if (colon <= 0) {
          throw new LexiconException("Malformed MWE metadata '" + chunk + "' in line: " + line);
        }
        var key = chunk.substring(0, colon).trim().toLowerCase(Locale.ENGLISH);
        var val = chunk.substring(colon + 1).trim();
        meta.put(key, val);
      }
    }
    return new ParsedLine(tokens, meta);
  }

  private static PosSpec parsePos(String rawPos, String firstToken, String line) {
    if (rawPos == null) {
      var sec = Character.isUpperCase(firstToken.charAt(0))
          ? SecondaryPos.ProperNoun
          : SecondaryPos.None;
      return new PosSpec(PrimaryPos.Noun, sec);
    }
    var parts = splitCsv(rawPos);
    if (parts.isEmpty() || parts.size() > 2) {
      throw new LexiconException("Invalid POS specification in MWE line: " + line);
    }
    var first = parts.getFirst();
    PrimaryPos primary;
    SecondaryPos secondary = SecondaryPos.None;
    if (PrimaryPos.exists(first)) {
      primary = PrimaryPos.converter().getEnum(first);
    } else if (SecondaryPos.exists(first)) {
      primary = PrimaryPos.Noun;
      secondary = SecondaryPos.converter().getEnum(first);
    } else {
      throw new LexiconException("Unknown POS '" + first + "' in MWE line: " + line);
    }
    if (parts.size() == 2) {
      var second = parts.get(1);
      if (!SecondaryPos.exists(second)) {
        throw new LexiconException("Unknown SecondaryPos '" + second + "' in MWE line: " + line);
      }
      secondary = SecondaryPos.converter().getEnum(second);
    }
    return new PosSpec(primary, secondary);
  }

  private static EnumSet<RootAttribute> parseAttributes(String rawAttrs, String line) {
    var attrs = EnumSet.noneOf(RootAttribute.class);
    if (rawAttrs == null) {
      return attrs;
    }
    for (var attr : splitCsv(rawAttrs)) {
      if (!RootAttribute.converter().enumExists(attr)) {
        throw new LexiconException("Unknown RootAttribute '" + attr + "' in MWE line: " + line);
      }
      attrs.add(RootAttribute.converter().getEnum(attr));
    }
    return attrs;
  }

  private static MweType parseType(String rawType, SecondaryPos secondaryPos, String line) {
    if (rawType == null) {
      return secondaryPos == SecondaryPos.ProperNoun ? MweType.PROPER : MweType.COMPOUND;
    }
    var type = MweType.fromString(rawType);
    if (type == null) {
      throw new LexiconException("Unknown Mwe type '" + rawType + "' in MWE line: " + line);
    }
    return type;
  }

  private static List<String> splitCsv(String value) {
    return Arrays.stream(value.split(","))
        .map(String::trim)
        .filter(s -> !s.isEmpty())
        .toList();
  }

  static void inferHeadVoicing(
      String word,
      PrimaryPos primaryPos,
      SecondaryPos secondaryPos,
      EnumSet<RootAttribute> attributes) {
    if (word.isEmpty() || (primaryPos != PrimaryPos.Noun && primaryPos != PrimaryPos.Adjective)) {
      return;
    }
    int vowelCount = ALPHABET.vowelCount(word);
    char last = word.charAt(word.length() - 1);
    boolean canVoice = secondaryPos != SecondaryPos.ProperNoun
        && secondaryPos != SecondaryPos.Abbreviation
        && !attributes.contains(RootAttribute.NoVoicing);

    if (canVoice
        && vowelCount > 1
        && ALPHABET.isStopConsonant(last)
        && !attributes.contains(RootAttribute.InverseHarmony)) {
      attributes.add(RootAttribute.Voicing);
    }
    if (word.endsWith("nk") || (word.endsWith("og") && vowelCount > 1)) {
      if (canVoice) {
        attributes.add(RootAttribute.Voicing);
      }
    } else if (vowelCount < 2 && !attributes.contains(RootAttribute.Voicing)) {
      attributes.add(RootAttribute.NoVoicing);
    }
  }
}
