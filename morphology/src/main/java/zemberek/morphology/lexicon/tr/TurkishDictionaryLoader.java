package zemberek.morphology.lexicon.tr;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import zemberek.core.enums.StringEnum;
import zemberek.core.enums.StringEnumMap;
import zemberek.core.io.Strings;
import zemberek.core.logging.Log;
import zemberek.core.text.TextIO;
import zemberek.core.turkish.PrimaryPos;
import zemberek.core.turkish.RootAttribute;
import zemberek.core.turkish.SecondaryPos;
import zemberek.core.turkish.Turkish;
import zemberek.core.turkish.TurkishAlphabet;
import zemberek.morphology.analysis.tr.PronunciationGuesser;
import zemberek.morphology.lexicon.DictionaryItem;
import zemberek.morphology.lexicon.LexiconException;
import zemberek.morphology.lexicon.RootLexicon;

public class TurkishDictionaryLoader {

  public static final List<String> DEFAULT_DICTIONARY_RESOURCES = List.of(
      "tr/master-dictionary.dict",
      "tr/non-tdk.dict",
      "tr/proper.dict",
      "tr/proper-from-corpus.dict",
      "tr/abbreviations.dict",
      "tr/person-names.dict"
  );
  static final Pattern DASH_QUOTE_MATCHER = Pattern.compile("['.]");

  private static List<String> splitTrimmed(String input, char delimiter, boolean omitEmpty) {
    List<String> result = new ArrayList<>();
    int start = 0;
    int len = input.length();
    for (int i = 0; i <= len; i++) {
      if (i == len || input.charAt(i) == delimiter) {
        String part = input.substring(start, i).trim();
        if (!omitEmpty || !part.isEmpty()) {
          result.add(part);
        }
        start = i + 1;
      }
    }
    return result;
  }

  public static RootLexicon loadDefaultDictionaries()
      throws IOException {
    return loadFromResources(DEFAULT_DICTIONARY_RESOURCES);
  }

  public static RootLexicon loadFromResources(String... resourcePaths)
      throws IOException {
    return loadFromResources(Arrays.asList(resourcePaths));
  }

  public static RootLexicon loadFromResources(Collection<String> resourcePaths)
      throws IOException {
    List<String> lines = new ArrayList<>();
    for (String resourcePath : resourcePaths) {
      lines.addAll(TextIO.loadLinesFromResource(resourcePath, "##"));
    }
    return load(lines);
  }

  public static RootLexicon load(File input) throws IOException {
    return loadWithProcessor(input, new TextLexiconProcessor());
  }

  public static RootLexicon loadInto(RootLexicon lexicon, File input) throws IOException {
    return loadWithProcessor(input, new TextLexiconProcessor(lexicon));
  }

  private static RootLexicon loadWithProcessor(File input, TextLexiconProcessor processor)
      throws IOException {
    try (BufferedReader reader = Files.newBufferedReader(input.toPath(), StandardCharsets.UTF_8)) {
      String line;
      while ((line = reader.readLine()) != null) {
        if (!processor.processLine(line)) {
          break;
        }
      }
    }
    return processor.getResult();
  }

  public static DictionaryItem loadFromString(String dictionaryLine) {
    String lemma = dictionaryLine;
    if (dictionaryLine.contains(" ")) {
      lemma = dictionaryLine.substring(0, dictionaryLine.indexOf(" "));
    }
    return load(dictionaryLine).getMatchingItems(lemma).get(0);
  }

  public static RootLexicon load(String... dictionaryLines) {
    TextLexiconProcessor processor = new TextLexiconProcessor();
    try {
      for (String s : dictionaryLines) {
        processor.processLine(s);
      }
      return processor.getResult();
    } catch (Exception e) {
      throw new LexiconException(
          "Cannot parse lines [" + Arrays.toString(dictionaryLines) + "] with reason: "
              + e.getMessage());
    }
  }

  public static RootLexicon load(Iterable<String> dictionaryLines) {
    TextLexiconProcessor processor = dictionaryLines instanceof Collection<?> c
        ? new TextLexiconProcessor(new RootLexicon(c.size()))
        : new TextLexiconProcessor();
    for (String s : dictionaryLines) {
      try {
        processor.processLine(s);
      } catch (Exception e) {
        throw new LexiconException("Cannot load line '" + s + "' with reason: " + e.getMessage());
      }
    }
    return processor.getResult();
  }

  enum MetaDataId implements StringEnum {
    POS("P"),
    ATTRIBUTES("A"),
    REF_ID("Ref"),
    ROOTS("Roots"),
    PRONUNCIATION("Pr"),
    SUFFIX("S"),
    INDEX("Index");

    static StringEnumMap<MetaDataId> toEnum = StringEnumMap.get(MetaDataId.class);
    String form;

    MetaDataId(String form) {
      this.form = form;
    }

    @Override
    public String getStringForm() {
      return form;
    }
  }

  // A simple class that holds raw word and metadata information. Represents a single line in dictionary.
  static class LineData {

    final String word;
    private final EnumMap<MetaDataId, String> metaData;

    LineData(String line) {
      this.word = Strings.subStringUntilFirst(line, " ");
      if (word.length() == 0) {
        throw new LexiconException("Line " + line + " has no word data!");
      }
      this.metaData = readMetadata(line);
    }

    String getMetaData(MetaDataId id) {
      return metaData == null ? null : metaData.get(id);
    }

    EnumMap<MetaDataId, String> readMetadata(String line) {
      String meta = line.substring(word.length()).trim();
      // No metadata defines, return.
      if (meta.isEmpty()) {
        return null;
      }
      // Check brackets.
      if (!meta.startsWith("[") || !meta.endsWith("]")) {
        throw new LexiconException(
            "Malformed metadata, missing brackets. Should be: [metadata]. Line: " + line);
      }
      // Strip brackets.
      meta = meta.substring(1, meta.length() - 1);
      EnumMap<MetaDataId, String> metadataIds = new EnumMap<>(MetaDataId.class);
      for (String chunk : splitTrimmed(meta, ';', true)) {
        if (!chunk.contains(":")) {
          throw new LexiconException("Line " + line + " has malformed meta-data chunk" + chunk
              + " it should have a ':' symbol.");
        }
        String tokenIdStr = Strings.subStringUntilFirst(chunk, ":").trim();
        if (!MetaDataId.toEnum.enumExists(tokenIdStr)) {
          throw new LexiconException(
              "Line " + line + " has malformed meta-data chunk" + chunk + " unknown chunk id:"
                  + tokenIdStr);
        }
        MetaDataId id = MetaDataId.toEnum.getEnum(tokenIdStr);
        String chunkData = Strings.subStringAfterFirst(chunk, ":").trim();
        if (chunkData.length() == 0) {
          throw new LexiconException("Line " + line + " has malformed meta-data chunk" + chunk
              + " no chunk data available");
        }
        if (metadataIds.containsKey(id)) {
          throw new LexiconException(
              "Line " + line + " has duplicate meta-data key " + tokenIdStr);
        }
        metadataIds.put(id, chunkData);
      }
      return metadataIds;
    }

    boolean containsMetaData(MetaDataId metaDataId) {
      return metaData != null && metaData.containsKey(metaDataId);
    }
  }

  static class TextLexiconProcessor {

    static final TurkishAlphabet alphabet = TurkishAlphabet.INSTANCE;

    final RootLexicon rootLexicon;
    List<LineData> lateEntries = new ArrayList<>();

    public TextLexiconProcessor() {
      this(new RootLexicon());
    }

    public TextLexiconProcessor(RootLexicon lexicon) {
      this.rootLexicon = lexicon;
    }

    public boolean processLine(String line) throws IOException {
      line = line.trim();
      if (line.length() == 0 || line.startsWith("##")) {
        return true;
      }
      try {
        LineData lineData = new LineData(line);
        // if a line contains references to other lines, we add them to lexicon later.
        if (!lineData.containsMetaData(MetaDataId.REF_ID) &&
            !lineData.containsMetaData(MetaDataId.ROOTS)) {
          rootLexicon.add(getItem(lineData));
        } else {
          lateEntries.add(lineData);
        }
      } catch (Exception e) {
        Log.info("Exception in line:" + line);
        throw new IOException(e);
      }
      return true;
    }

    public RootLexicon getResult() {
      for (LineData lateEntry : lateEntries) {
        if (lateEntry.containsMetaData(MetaDataId.REF_ID)) {
          String referenceId = lateEntry.getMetaData(MetaDataId.REF_ID);
          if (!referenceId.contains("_")) {
            referenceId = referenceId + "_Noun";
          }
          DictionaryItem refItem = rootLexicon.getItemById(referenceId);
          if (refItem == null) {
            Log.warn("Cannot find reference item id " + referenceId);
          }
          DictionaryItem item = getItem(lateEntry);
          item.setReferenceItem(refItem);
          rootLexicon.add(item);
        }
        // this is a compound lemma with P3sg in it. Such as atkuyruğu
        if (lateEntry.containsMetaData(MetaDataId.ROOTS)) {
          PosInfo posInfo = getPosData(lateEntry.getMetaData(MetaDataId.POS), lateEntry.word);
          DictionaryItem item = rootLexicon.getItemById(
              DictionaryItem.generateId(lateEntry.word, posInfo.primaryPos, posInfo.secondaryPos, 0));
          if (item == null) {
            item = getItem(lateEntry); // we generate an item and add it.
            rootLexicon.add(item);
          }
          String r = lateEntry.getMetaData(MetaDataId.ROOTS); // at-kuyruk
          String root = alphabet.normalizeCircumflex(r.replaceAll("-", "")); // atkuyruk

          if (r.contains("-")) { // r = kuyruk
            r = r.substring(r.indexOf('-') + 1);
          }
          List<DictionaryItem> refItems = rootLexicon
              .getMatchingItems(r); // check lexicon for [kuyruk]

          EnumSet<RootAttribute> attrSet  = EnumSet.noneOf(RootAttribute.class);
          DictionaryItem refItem;
          if (refItems.size() > 0) {
            // Prefer non-dummy Noun (SecondaryPos.None first), then other Noun, non-Verb, lowest index.
            refItems.sort(COMPOUND_REF_COMPARATOR);
            // grab the first Dictionary item matching to kuyruk. We will use it's attributes.
            refItem = refItems.get(0);
            attrSet = refItem.attributes.clone();
          } else {
            inferMorphemicAttributes(root, posInfo, attrSet);
          }
          attrSet.add(RootAttribute.CompoundP3sgRoot);
          if (item.attributes.contains(RootAttribute.Ext)) {
            attrSet.add(RootAttribute.Ext);
          }
          if (item.attributes.contains(RootAttribute.Vulgar)) {
            attrSet.add(RootAttribute.Vulgar);
          }

          int index = 0;
          while (rootLexicon.getItemById(
              DictionaryItem.generateId(root, item.primaryPos, item.secondaryPos, index)) != null) {
            index++;
          }
          // generate a fake lemma for atkuyruk, use kuyruk's attributes.
          // But do not allow voicing.
          DictionaryItem fakeRoot = new DictionaryItem(
              root,
              root,
              root,
              item.primaryPos,
              item.secondaryPos,
              attrSet,
              index);
          fakeRoot.attributes.add(RootAttribute.Dummy);
          fakeRoot.attributes.remove(RootAttribute.Voicing);
          fakeRoot.setReferenceItem(item);
          rootLexicon.add(fakeRoot);
        }
      }
      return rootLexicon;
    }

    PronunciationGuesser pronunciationGuesser = new PronunciationGuesser();

    DictionaryItem getItem(LineData data) {
      PosInfo posInfo = getPosData(data.getMetaData(MetaDataId.POS), data.word);
      String attributesString = data.getMetaData(MetaDataId.ATTRIBUTES);

      Locale locale = Turkish.LOCALE;
      if(attributesString!=null && attributesString.contains(RootAttribute.LocaleEn.name())) {
        locale = Locale.ENGLISH;
      }

      String cleanWord = generateRoot(data.word, posInfo, locale);

      String indexStr = data.getMetaData(MetaDataId.INDEX);
      int index = 0;
      if (indexStr != null) {
        index = Integer.parseInt(indexStr);
      }

      String pronunciation = data.getMetaData(MetaDataId.PRONUNCIATION);
      List<String> alternativePronunciations = List.of();
      boolean pronunciationGuessed = false;
      SecondaryPos secondaryPos = posInfo.secondaryPos;
      if (pronunciation == null) {
        pronunciationGuessed = true;
        if (posInfo.primaryPos == PrimaryPos.Punctuation) {
          //TODO: what to do with pronunciations of punctuations? For now we give them a generic one.
          pronunciation = "a";
        } else {
          String pronSource = cleanWord.indexOf('-') >= 0 ? cleanWord.replace("-", "") : cleanWord;
          if (pronSource.isEmpty()) {
            pronSource = cleanWord;
          }
          if (secondaryPos == SecondaryPos.Abbreviation) {
            pronunciation = pronunciationGuesser.guessForAbbreviation(pronSource);
          } else if (alphabet.containsVowel(pronSource)) {
            pronunciation = pronunciationGuesser.replaceEnglishSpecificChars(pronSource);
          } else if (secondaryPos == SecondaryPos.ProperNoun && pronSource.indexOf('y') >= 0) {
            // Foreign proper nouns whose only vowel is 'y' (e.g. Lynn, Byrd, Wynn, Gypsy, Lynx)
            // should not be spelled letter-by-letter; map 'y' to 'i' for vowel harmony.
            pronunciation = pronunciationGuesser.replaceEnglishSpecificChars(pronSource)
                .replace('y', 'i');
          } else {
            pronunciation = pronunciationGuesser.toTurkishLetterPronunciations(pronSource);
          }
        }
      } else if (pronunciation.indexOf(',') >= 0) {
        List<String> parts = splitTrimmed(pronunciation.toLowerCase(locale), ',', true);
        if (parts.isEmpty()) {
          throw new LexiconException("Empty pronunciation in: " + data.word);
        }
        if (posInfo.primaryPos == PrimaryPos.Verb) {
          parts = parts.stream().map(this::stripVerbInfinitive).toList();
        }
        pronunciation = parts.get(0);
        alternativePronunciations = parts.subList(1, parts.size());
      } else {
        pronunciation = pronunciation.toLowerCase(locale);
        if (posInfo.primaryPos == PrimaryPos.Verb) {
          pronunciation = stripVerbInfinitive(pronunciation);
        }
      }

      EnumSet<RootAttribute> attributes = morphemicAttributes(
          attributesString,
          pronunciation,
          posInfo);

      if (pronunciationGuessed &&
          (secondaryPos == SecondaryPos.ProperNoun || secondaryPos == SecondaryPos.Abbreviation)) {
        attributes.add(RootAttribute.PronunciationGuessed);
      }

      // here if there is an item with same lemma and pos values but attributes are different,
      // we increment the index.
      while (true) {
        String id = DictionaryItem.generateId(data.word, posInfo.primaryPos, secondaryPos, index);
        DictionaryItem existingItem = rootLexicon.getItemById(id);
        if (existingItem != null && existingItem.id.equals(id)) {
          if (attributesEqualIgnoringGuessed(attributes, existingItem.attributes)) {
            Log.warn("Item already defined : %s", existingItem);
            break;
          } else {
            index++;
          }
        } else {
          break;
        }
      }

      return new DictionaryItem(
          data.word,
          cleanWord,
          pronunciation,
          posInfo.primaryPos,
          secondaryPos,
          attributes,
          index,
          alternativePronunciations);
    }

    String generateRoot(String word, PosInfo posInfo, Locale locale) {
      if (posInfo.primaryPos == PrimaryPos.Punctuation) {
        return word;
      }
      // Strip -mek -mak from verbs.
      if (posInfo.primaryPos == PrimaryPos.Verb && isVerb(word)) {
        word = word.substring(0, word.length() - 3);
      }
      //TODO: not sure if we should remove diacritics or convert to lowercase.
      // Lowercase and normalize diacritics.
      word = alphabet.normalizeCircumflex(word.toLowerCase(locale));
      // Remove dashes
      return DASH_QUOTE_MATCHER.matcher(word).replaceAll("");
    }

    PosInfo getPosData(String posStr, String word) {
      if (posStr == null) {
        //infer the type.
        return new PosInfo(inferPrimaryPos(word), inferSecondaryPos(word));
      } else {
        PrimaryPos primaryPos = null;
        SecondaryPos secondaryPos = null;
        List<String> tokens = splitTrimmed(posStr, ',', false);

        if (tokens.size() > 2) {
          throw new RuntimeException("Only two POS tokens are allowed in data chunk:" + posStr);
        }

        for (String token : tokens) {
          if (!PrimaryPos.exists(token) && !SecondaryPos.exists(token)) {
            throw new RuntimeException(
                "Unrecognized pos data [" + token + "] in data chunk:" + posStr);
          }
        }

        // Ques POS causes some trouble here. Because it is defined in both primary and secondary pos.
        for (String token : tokens) {

          if (PrimaryPos.exists(token)) {
            if (primaryPos == null) {
              primaryPos = PrimaryPos.converter().getEnum(token);
              continue;
            } else if (!SecondaryPos.exists(token)) {
              throw new RuntimeException("Multiple primary pos in data chunk:" + posStr);
            }
          }

          if (SecondaryPos.exists(token)) {
            if (secondaryPos == null) {
              secondaryPos = SecondaryPos.converter().getEnum(token);
            } else if (!PrimaryPos.exists(token)) {
              throw new RuntimeException("Multiple secondary pos in data chunk:" + posStr);
            }
          }
        }
        // If there are no primary or secondary pos defined, try to infer them.
        if (primaryPos == null) {
          primaryPos = inferPrimaryPos(word);
        }
        if (secondaryPos == null) {
          secondaryPos = inferSecondaryPos(word);
        }
        return new PosInfo(primaryPos, secondaryPos);
      }

    }

    private PrimaryPos inferPrimaryPos(String word) {
      return isVerb(word) ? PrimaryPos.Verb : PrimaryPos.Noun;
    }

    private String stripVerbInfinitive(String word) {
      return isVerb(word) ? word.substring(0, word.length() - 3) : word;
    }

    private boolean isVerb(String word) {
      return Character.isLowerCase(word.charAt(0))
          && word.length() > 3
          && (word.endsWith("mek") || word.endsWith("mak"));
    }

    private SecondaryPos inferSecondaryPos(String word) {
      if (Character.isUpperCase(word.charAt(0))) {
        return SecondaryPos.ProperNoun;
      } else {
        return SecondaryPos.None;
      }
    }

    private EnumSet<RootAttribute> morphemicAttributes(String data, String word, PosInfo posData) {
      EnumSet<RootAttribute> attributesList = EnumSet.noneOf(RootAttribute.class);
      if (data == null) {
        //  if (!posData.primaryPos.equals(PrimaryPos.Punctuation))
        inferMorphemicAttributes(word, posData, attributesList);
      } else {
        for (String s : splitTrimmed(data, ',', false)) {
          if (!RootAttribute.converter().enumExists(s)) {
            throw new RuntimeException(
                "Unrecognized attribute data [" + s + "] in data chunk :[" + data + "]");
          }
          RootAttribute rootAttribute = RootAttribute.converter().getEnum(s);
          attributesList.add(rootAttribute);
        }
        inferMorphemicAttributes(word, posData, attributesList);
      }
      return EnumSet.copyOf(attributesList);
    }

    private static final Set<String> COMPOUND_MONOSYLLABIC_VERBS = Set.of(
        "başvur", "dışavur", "usavur",
        "elver", "sözver", "yerver", "boşver", "koyver", "koyuver", "salıver", "deyiver",
        "devral", "feyzal", "satınal", "yeral",
        "yapadur");

    private static boolean isCompoundMonosyllabicVerbStem(String stem) {
      return stem.endsWith("ol")
          || stem.endsWith("gel")
          || stem.endsWith("kal")
          || stem.endsWith("gör")
          || stem.endsWith("bul")
          || COMPOUND_MONOSYLLABIC_VERBS.contains(stem);
    }

    private static final Comparator<DictionaryItem> COMPOUND_REF_COMPARATOR =
        Comparator.comparing((DictionaryItem i) -> i.hasAttribute(RootAttribute.Dummy))
            .thenComparingInt(i -> i.primaryPos == PrimaryPos.Noun
                ? (i.secondaryPos == SecondaryPos.None ? 0 : 1)
                : (i.primaryPos == PrimaryPos.Verb ? 3 : 2))
            .thenComparingInt(i -> i.index);

    private static boolean attributesEqualIgnoringGuessed(
        EnumSet<RootAttribute> a, EnumSet<RootAttribute> b) {
      EnumSet<RootAttribute> aNorm = a.clone();
      EnumSet<RootAttribute> bNorm = b.clone();
      aNorm.remove(RootAttribute.PronunciationGuessed);
      bNorm.remove(RootAttribute.PronunciationGuessed);
      return aNorm.equals(bNorm);
    }

    private void inferMorphemicAttributes(
        String word,
        PosInfo posData,
        Set<RootAttribute> attributes) {

      char last = word.charAt(word.length() - 1);
      boolean lastCharIsVowel = alphabet.isVowel(last);

      int vowelCount = alphabet.vowelCount(word);
      switch (posData.primaryPos) {
        case Verb:
          // if a verb ends with a wovel, and -Iyor suffix is appended, last vowel drops.
          if (lastCharIsVowel) {
            attributes.add(RootAttribute.ProgressiveVowelDrop);
            attributes.add(RootAttribute.Passive_In);
          }
          // if verb has more than 1 syllable and there is no Aorist_A label, add Aorist_I.
          if (vowelCount > 1 && !attributes.contains(RootAttribute.Aorist_A)) {
            attributes.add(RootAttribute.Aorist_I);
          }
          // if verb has 1 syllable and there is no Aorist_I label, add Aorist_A
          if (vowelCount == 1 && !attributes.contains(RootAttribute.Aorist_I)) {
            attributes.add(RootAttribute.Aorist_A);
          }
          if (last == 'l') {
            attributes.add(RootAttribute.Passive_In);
          }
          if (lastCharIsVowel
              || ((last == 'l' || last == 'r') && vowelCount > 1
                  && !isCompoundMonosyllabicVerbStem(word))) {
            attributes.add(RootAttribute.Causative_t);
          }
          break;
        case Noun:
        case Adjective:
        case Duplicator:
        case Numeral:
          // if a noun, adjective, or numeral has more than one syllable and last letter is a stop consonant, add voicing.
          if (vowelCount > 1
              && alphabet.isStopConsonant(last)
              && posData.secondaryPos != SecondaryPos.ProperNoun
              && posData.secondaryPos != SecondaryPos.Abbreviation
              && !attributes.contains(RootAttribute.NoVoicing)
              && !attributes.contains(RootAttribute.InverseHarmony)) {
            attributes.add(RootAttribute.Voicing);
          }
          if (word.endsWith("nk") || (word.endsWith("og") && vowelCount > 1)) {
            if (!attributes.contains(RootAttribute.NoVoicing)
                && posData.secondaryPos != SecondaryPos.ProperNoun
                && posData.secondaryPos != SecondaryPos.Abbreviation) {
              attributes.add(RootAttribute.Voicing);
            }
          } else if (vowelCount < 2 && !attributes.contains(RootAttribute.Voicing)) {
            attributes.add(RootAttribute.NoVoicing);
          }
          break;
      }
    }

  }

  static class PosInfo {

    PrimaryPos primaryPos;
    SecondaryPos secondaryPos;

    PosInfo(PrimaryPos primaryPos, SecondaryPos secondaryPos) {
      this.primaryPos = primaryPos;
      this.secondaryPos = secondaryPos;
    }

    @Override
    public String toString() {
      return primaryPos.shortForm + "-" + secondaryPos.shortForm;
    }
  }
}

