package zemberek.morphology.lexicon.tr;

import static zemberek.core.turkish.PrimaryPos.Noun;
import static zemberek.core.turkish.PrimaryPos.Punctuation;
import static zemberek.core.turkish.PrimaryPos.Verb;
import static zemberek.core.turkish.RootAttribute.Doubling;
import static zemberek.core.turkish.RootAttribute.InverseHarmony;
import static zemberek.core.turkish.RootAttribute.LastVowelDrop;
import static zemberek.core.turkish.RootAttribute.NoVoicing;
import static zemberek.core.turkish.RootAttribute.Voicing;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import org.junit.Assert;
import org.junit.Ignore;
import org.junit.Test;
import zemberek.core.io.SimpleTextReader;
import zemberek.core.io.SimpleTextWriter;
import zemberek.core.io.Strings;
import zemberek.core.turkish.RootAttribute;
import zemberek.core.turkish.SecondaryPos;
import zemberek.morphology.lexicon.DictionaryItem;
import zemberek.morphology.lexicon.RootLexicon;

public class TurkishDictionaryLoaderTest {

  private static ItemAttrPair testPair(String s, RootAttribute... attrs) {
    return new ItemAttrPair(s, EnumSet.copyOf(Arrays.asList(attrs)));
  }

  @Test
  public void loadNounsFromFileTest() throws IOException {
    RootLexicon items = TurkishDictionaryLoader
        .load(new File(TurkishDictionaryLoaderTest.class.getClassLoader()
            .getResource("test-lexicon-nouns.txt").getFile()));

    Assert.assertFalse(items.isEmpty());
    for (DictionaryItem item : items) {
      Assert.assertSame(item.primaryPos, Noun);
    }
  }

  @Test
  public void nounInferenceTest() {
    DictionaryItem item = getItem("elma");
    Assert.assertEquals("elma", item.lemma);
    Assert.assertEquals("elma", item.root);
    Assert.assertEquals(Noun, item.primaryPos);

    item = getItem("elma [P:Noun]");
    Assert.assertEquals("elma", item.lemma);
    Assert.assertEquals("elma", item.root);
    Assert.assertEquals(Noun, item.primaryPos);
  }

  private DictionaryItem getItem(String itemStr) {
    return TurkishDictionaryLoader.loadFromString(itemStr);
  }

  private DictionaryItem getLastItem(String... itemStr) {
    String last = Strings.subStringUntilFirst(itemStr[itemStr.length - 1], " ");
    return TurkishDictionaryLoader.load(itemStr).getMatchingItems(last).get(0);
  }

  @Test
  public void verbInferenceTest() {
    DictionaryItem item = getItem("gelmek");
    Assert.assertEquals("gel", item.root);
    Assert.assertEquals("gelmek", item.lemma);
    Assert.assertEquals(Verb, item.primaryPos);

    String[] verbs = {"germek", "yarmak", "salmak", "yermek [P:Verb]", "etmek [P:Verb; A:Voicing]",
        "etmek [A:Voicing]",
        "yıkanmak [A:Reflexive]", "küfretmek [A:Voicing, Aorist_A]"};
    for (String verb : verbs) {
      item = getItem(verb);
      Assert.assertEquals(Verb, item.primaryPos);
    }
  }

  @Test
  public void compoundTest() {
    DictionaryItem item = getLastItem("kuyruk", "atkuyruğu [A:CompoundP3sg; Roots:at-kuyruk]");
    Assert.assertEquals("atkuyruğu", item.lemma);
    Assert.assertEquals(Noun, item.primaryPos);
  }

  @Test
  public void voicingInferenceTest() {
    DictionaryItem item = TurkishDictionaryLoader.loadFromString("aort [A:NoVoicing]");
    Assert.assertEquals("aort", item.root);
    Assert.assertEquals(Noun, item.primaryPos);
    Assert.assertTrue(item.hasAttribute(RootAttribute.NoVoicing));
    Assert.assertFalse(item.hasAttribute(RootAttribute.Voicing));

    item = TurkishDictionaryLoader.loadFromString("at");
    Assert.assertEquals("at", item.root);
    Assert.assertEquals(Noun, item.primaryPos);
    Assert.assertTrue(item.hasAttribute(RootAttribute.NoVoicing));
    Assert.assertFalse(item.hasAttribute(RootAttribute.Voicing));
  }

  @Test
  public void punctuationTest() {
    DictionaryItem item = TurkishDictionaryLoader.loadFromString("… [P:Punc]");
    Assert.assertEquals("…", item.root);
    Assert.assertEquals(Punctuation, item.primaryPos);
  }

  @Test
  public void properNounsShouldNotHaveVoicingAutomaticallyTest() {
    DictionaryItem item = TurkishDictionaryLoader.loadFromString("Tokat");
    Assert.assertEquals("tokat", item.root);
    Assert.assertEquals(Noun, item.primaryPos);
    Assert.assertEquals(SecondaryPos.ProperNoun, item.secondaryPos);
    Assert.assertFalse(item.hasAttribute(RootAttribute.Voicing));

    item = TurkishDictionaryLoader.loadFromString("Dink");
    Assert.assertEquals("dink", item.root);
    Assert.assertEquals(Noun, item.primaryPos);
    Assert.assertEquals(SecondaryPos.ProperNoun, item.secondaryPos);
    Assert.assertFalse(item.hasAttribute(RootAttribute.Voicing));
  }

  @Test
  public void nounVoicingTest() {
    String[] voicing = {"kabak", "kabak [A:Voicing]", "psikolog", "havuç", "turp [A:Voicing]",
        "galip", "nohut", "cenk", "kükürt"};
    for (String s : voicing) {
      DictionaryItem item = TurkishDictionaryLoader.loadFromString(s);
      Assert.assertEquals(Noun, item.primaryPos);
      Assert.assertTrue("error in:" + s, item.hasAttribute(RootAttribute.Voicing));
    }

    String[] novoicing = {"kek", "link [A:NoVoicing]", "top", "kulp", "takat [A:NoVoicing]"};
    for (String s : novoicing) {
      DictionaryItem item = TurkishDictionaryLoader.loadFromString(s);
      Assert.assertEquals(Noun, item.primaryPos);
      Assert.assertTrue("error in:" + s, item.hasAttribute(NoVoicing));
    }
  }

  @Test
  public void referenceTest1() {
    String[] ref = {"ad", "ad [A:Doubling,InverseHarmony]", "soy",
        "soyadı [A:CompoundP3sg; Roots:soy-ad]"};
    RootLexicon lexicon = TurkishDictionaryLoader.load(ref);
    DictionaryItem item = lexicon.getItemById("soyadı_Noun");
    Assert.assertNotNull(item);
    Assert.assertFalse(item.attributes.contains(RootAttribute.Doubling));
  }

  @Test
  public void referenceTest2() {
    String[] ref = {"ad", "ad [A:Doubling,InverseHarmony;Index:1]", "soy",
        "soyadı [A:CompoundP3sg; Roots:soy-ad]"};
    RootLexicon lexicon = TurkishDictionaryLoader.load(ref);
    DictionaryItem item = lexicon.getItemById("soyadı_Noun");
    Assert.assertNotNull(item);
    Assert.assertFalse(item.attributes.contains(RootAttribute.Doubling));
  }

  @Test
  public void pronunciation1() {
    String[] ref = {
        "VST [P:Noun, Abbrv; Pr:viesti]",
        "VST [P:Noun, Abbrv; Pr:vesete; Ref:VST_Noun_Abbrv; Index:2]"};
    RootLexicon lexicon = TurkishDictionaryLoader.load(ref);
    DictionaryItem item = lexicon.getItemById("VST_Noun_Abbrv");
    Assert.assertNotNull(item);
    DictionaryItem item2 = lexicon.getItemById("VST_Noun_Abbrv_2");
    Assert.assertNotNull(item2);
    Assert.assertEquals(item, item2.getReferenceItem());
  }

  @Test
  public void implicitP3sgTest() {
    String[] lines = {
        "üzeri [A:CompoundP3sg;Roots:üzer]"};
    RootLexicon lexicon = TurkishDictionaryLoader.load(lines);
    Assert.assertEquals(2, lexicon.size());
  }

  @Test
  public void nounAttributesTest() {

    List<ItemAttrPair> testList = List.of(
        testPair("takat [A:NoVoicing, InverseHarmony]", NoVoicing, InverseHarmony),
        testPair("nakit [A: LastVowelDrop]", Voicing, LastVowelDrop),
        testPair("ret [A:Voicing, Doubling]", Voicing, Doubling)
    );
    for (ItemAttrPair pair : testList) {
      DictionaryItem item = TurkishDictionaryLoader.loadFromString(pair.str);
      Assert.assertEquals(Noun, item.primaryPos);
      Assert.assertEquals("error in:" + pair.str, pair.attrs, item.attributes);
    }
  }

  @Test(expected = zemberek.morphology.lexicon.LexiconException.class)
  public void duplicateMetadataKeyShouldFailTest() {
    TurkishDictionaryLoader.loadFromString("aktrist [A:Ext; A:NoVoicing]");
  }

  @Test
  public void defaultDictionariesMultiPosPhoneticConsistencyTest() throws IOException {
    RootLexicon lexicon = TurkishDictionaryLoader.loadFromResources(
        "tr/master-dictionary.dict",
        "tr/non-tdk.dict"
    );
    EnumSet<RootAttribute> phoneticAttrs = EnumSet.of(
        NoVoicing, Voicing, InverseHarmony, LastVowelDrop, Doubling
    );
    java.util.Set<String> intentionalExceptions = java.util.Set.of(
        "bol", "kalp", "nefis", "kadir"
    );
    java.util.Map<String, List<DictionaryItem>> byLemma = new java.util.HashMap<>();
    for (DictionaryItem item : lexicon) {
      if (item.index == 0
          && item.getReferenceItem() == null
          && !item.hasAttribute(RootAttribute.Dummy)
          && (item.primaryPos == Noun || item.primaryPos == zemberek.core.turkish.PrimaryPos.Adjective)) {
        byLemma.computeIfAbsent(item.lemma, k -> new java.util.ArrayList<>()).add(item);
      }
    }
    for (java.util.Map.Entry<String, List<DictionaryItem>> entry : byLemma.entrySet()) {
      String lemma = entry.getKey();
      if (intentionalExceptions.contains(lemma)) {
        continue;
      }
      List<DictionaryItem> items = entry.getValue();
      if (items.size() > 1) {
        EnumSet<RootAttribute> expected = EnumSet.copyOf(items.get(0).attributes);
        expected.retainAll(phoneticAttrs);
        for (int i = 1; i < items.size(); i++) {
          EnumSet<RootAttribute> actual = EnumSet.copyOf(items.get(i).attributes);
          actual.retainAll(phoneticAttrs);
          Assert.assertEquals(
              "Phonetic attribute mismatch between Noun and Adjective for lemma: " + lemma,
              expected,
              actual
          );
        }
      }
    }
  }

  @Test
  public void compoundMonosyllabicVerbYapadurDoesNotGetCausativeT() {
    DictionaryItem yapadur = TurkishDictionaryLoader.loadFromString("yapadurmak");
    Assert.assertFalse(yapadur.hasAttribute(RootAttribute.Causative_t));

    // Non-compound -durmak verbs must keep Causative_t (doldurt, durdurt, uydurt)
    for (String v : new String[] {"doldurmak", "durdurmak", "uydurmak", "kondurmak"}) {
      DictionaryItem item = TurkishDictionaryLoader.loadFromString(v);
      Assert.assertTrue("Expected Causative_t on: " + v, item.hasAttribute(RootAttribute.Causative_t));
    }
  }

  @Test
  public void compoundRootsPreferNounOverVerbAndLoopFakeRootIndex() {
    RootLexicon lexicon = TurkishDictionaryLoader.load(
        "ekmek", // Verb with Aorist_A
        "ekmek [P:Noun]",
        "kuş",
        "kuşekmeği [A:CompoundP3sg; Roots:kuş-ekmek]",
        "göl",
        "baş",
        "gölbaş",
        "gölbaş [A:InverseHarmony]",
        "gölbaşı [A:CompoundP3sg; Roots:göl-baş]");

    DictionaryItem kusekmek = lexicon.getItemById("kuşekmek_Noun");
    Assert.assertNotNull(kusekmek);
    Assert.assertTrue(kusekmek.hasAttribute(RootAttribute.CompoundP3sgRoot));
    Assert.assertFalse("Noun dummy root must not inherit Verb Aorist_A",
        kusekmek.hasAttribute(RootAttribute.Aorist_A));

    // When both index 0 and index 1 already exist, fakeRoot must get index 2 rather than colliding
    DictionaryItem golbasDummy = lexicon.getItemById("gölbaş_Noun_2");
    Assert.assertNotNull(golbasDummy);
    Assert.assertTrue(golbasDummy.hasAttribute(RootAttribute.Dummy));
    Assert.assertTrue(golbasDummy.hasAttribute(RootAttribute.CompoundP3sgRoot));
  }

  @Test
  public void pronunciationGuessedDoesNotCreateDuplicateIndexOnCollision() {
    RootLexicon lexicon = TurkishDictionaryLoader.load(
        "Google [Pr:gugıl]",
        "Google");
    Assert.assertEquals(1, lexicon.getMatchingItems("Google").size());
    Assert.assertEquals("gugıl", lexicon.getItemById("Google_Noun_Prop").pronunciation);
  }

  @Test
  public void yOnlyProperNounsAreNotSpelledLetterByLetter() {
    Assert.assertEquals("linn", TurkishDictionaryLoader.loadFromString("Lynn").pronunciation);
    Assert.assertEquals("vinn", TurkishDictionaryLoader.loadFromString("Wynn").pronunciation);
    Assert.assertEquals("bird", TurkishDictionaryLoader.loadFromString("Byrd").pronunciation);
    Assert.assertEquals("links", TurkishDictionaryLoader.loadFromString("Lynx").pronunciation);
    Assert.assertEquals("gipsi", TurkishDictionaryLoader.loadFromString("Gypsy").pronunciation);
    Assert.assertEquals("rhithm", TurkishDictionaryLoader.loadFromString("Rhythm").pronunciation);
  }

  @Test
  public void monosyllabicOgDoesNotVoiceAndMultisyllabicNumeralVoices() {
    DictionaryItem drog = TurkishDictionaryLoader.loadFromString("drog");
    Assert.assertFalse(drog.hasAttribute(RootAttribute.Voicing));
    Assert.assertTrue(drog.hasAttribute(NoVoicing));

    DictionaryItem pog = TurkishDictionaryLoader.loadFromString("pog [P:Adj]");
    Assert.assertFalse(pog.hasAttribute(RootAttribute.Voicing));
    Assert.assertTrue(pog.hasAttribute(NoVoicing));

    DictionaryItem psikolog = TurkishDictionaryLoader.loadFromString("psikolog");
    Assert.assertTrue(psikolog.hasAttribute(RootAttribute.Voicing));

    DictionaryItem cenk = TurkishDictionaryLoader.loadFromString("cenk");
    Assert.assertTrue(cenk.hasAttribute(RootAttribute.Voicing));

    DictionaryItem bucuk = TurkishDictionaryLoader.loadFromString("buçuk [P:Num, Card]");
    Assert.assertTrue(bucuk.hasAttribute(RootAttribute.Voicing));

    DictionaryItem kirk = TurkishDictionaryLoader.loadFromString("kırk [P:Num, Card]");
    Assert.assertFalse(kirk.hasAttribute(RootAttribute.Voicing));
    Assert.assertTrue(kirk.hasAttribute(NoVoicing));

    DictionaryItem dort = TurkishDictionaryLoader.loadFromString("dört [P:Num, Card; A:Voicing]");
    Assert.assertTrue(dort.hasAttribute(RootAttribute.Voicing));
    Assert.assertFalse(dort.hasAttribute(NoVoicing));
  }

  @Test
  @Ignore("Not a unit Test. Converts word histogram to word list")
  public void prepareWordListFromHistogram() throws IOException {
    List<String> hist = SimpleTextReader
        .trimmingUTF8Reader(new File("test/data/all-turkish-noproper.txt.tr")).asStringList();
    List<String> all = new ArrayList<>();
    for (String s : hist) {
      all.add(Strings.subStringUntilFirst(s, " ").trim());
    }
    SimpleTextWriter.oneShotUTF8Writer(
            new File(TurkishDictionaryLoaderTest.class.getClassLoader()
                .getResource("z2-vocab.tr").getFile()))
        .writeLines(all);
  }

  @Test
  @Ignore("Not a unit test")
  public void shouldPrintItemsInDevlDictionary() throws IOException {
    RootLexicon items = TurkishDictionaryLoader
        .load(new File(TurkishDictionaryLoaderTest.class.getClassLoader()
            .getResource("dev-lexicon.txt").getFile()));
    for (DictionaryItem item : items) {
      System.out.println(item);
    }
  }

  @Test
  @Ignore("Not a unit test")
  public void saveFullAttributes() throws IOException {
    RootLexicon items = TurkishDictionaryLoader.loadDefaultDictionaries();
    PrintWriter p = new PrintWriter(new File("dictionary-all-attributes.txt"), "utf-8");
    for (DictionaryItem item : items) {
      p.println(item.toString());
    }
  }

  private static class ItemAttrPair {

    String str;
    EnumSet<RootAttribute> attrs;

    private ItemAttrPair(String str, EnumSet<RootAttribute> attrs) {
      this.str = str;
      this.attrs = attrs;
    }
  }


}
