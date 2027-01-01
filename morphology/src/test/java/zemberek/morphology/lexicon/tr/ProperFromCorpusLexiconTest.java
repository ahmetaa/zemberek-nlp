package zemberek.morphology.lexicon.tr;

import org.junit.Assert;
import org.junit.BeforeClass;
import org.junit.Test;
import zemberek.core.turkish.RootAttribute;
import zemberek.core.turkish.SecondaryPos;
import zemberek.morphology.TurkishMorphology;
import zemberek.morphology.lexicon.DictionaryItem;
import zemberek.morphology.lexicon.RootLexicon;

public class ProperFromCorpusLexiconTest {

  private static TurkishMorphology morphology;
  private static RootLexicon lexicon;

  @BeforeClass
  public static void setUp() {
    morphology = TurkishMorphology.createWithDefaults();
    lexicon = morphology.getLexicon();
  }

  private static boolean hasLexicalProper(String word, String expectedLemma) {
    return morphology.analyze(word).getAnalysisResults().stream()
        .anyMatch(sa -> sa.isKnownLexical()
            && sa.getDictionaryItem().secondaryPos == SecondaryPos.ProperNoun
            && expectedLemma.equals(sa.getDictionaryItem().lemma));
  }

  @Test
  public void yOnlyProperNounsShouldUseCuratedPronunciations() {
    String[][] valid = {
        {"Brych'in", "Brych"},
        {"Byrd'ün", "Byrd"},
        {"Gypsy'nin", "Gypsy"},
        {"Lynn'in", "Lynn"},
        {"Lynx'in", "Lynx"},
        {"Mcfly'ın", "Mcfly"},
        {"Rhythm'ın", "Rhythm"},
        {"Wynn'in", "Wynn"},
    };
    for (String[] pair : valid) {
      Assert.assertTrue(
          "Expected lexical ProperNoun parse for " + pair[0],
          hasLexicalProper(pair[0], pair[1]));
    }
    Assert.assertFalse(hasLexicalProper("Mcfly'ye", "Mcfly"));
    Assert.assertFalse(hasLexicalProper("Byrd'ye", "Byrd"));
  }

  @Test
  public void localeEnUppercaseIProperNounsShouldMatchBothIAndDottedI() {
    String[][] pairs = {
        {"Intel'in", "Intel"},
        {"İntel'in", "Intel"},
        {"INTEL'İN", "Intel"},
        {"Ikea'da", "Ikea"},
        {"İkea'da", "Ikea"},
        {"Instagram'da", "Instagram"},
        {"İnstagram'da", "İnstagram"},
        {"Irene'nin", "Irene"},
        {"İrene'nin", "İrene"},
        {"Ivan'a", "Ivan"},
        {"İvan'a", "İvan"},
        {"Igor'un", "Igor"},
        {"İgor'un", "İgor"},
        {"Iniesta'nın", "Iniesta"},
        {"İniesta'nın", "İniesta"},
        {"Indiana'da", "Indiana"},
        {"İndiana'da", "İndiana"},
        {"Isuzu'nun", "Isuzu"},
        {"İsuzu'nun", "İsuzu"},
        {"Israel'de", "Israel"},
        {"İsrael'de", "Israel"},
    };
    for (String[] pair : pairs) {
      Assert.assertTrue(
          "Expected lexical ProperNoun parse for " + pair[0],
          hasLexicalProper(pair[0], pair[1]));
    }
    // Hybrid foreign-only İ-dupes stay removed and resolve via their LocaleEn I-entry
    for (String removedId : new String[]{
        "İnfo_Noun_Prop", "İntercontinental_Noun_Prop", "İnternational_Noun_Prop",
        "İsaac_Noun_Prop", "İsrael_Noun_Prop", "İtalia_Noun_Prop"}) {
      Assert.assertNull("Expected hybrid İ-dupe to be absent: " + removedId, lexicon.getItemById(removedId));
    }

    // Short English proper nouns must not collide with common Turkish words or İtalya via LocaleEn
    Assert.assertFalse(hasLexicalProper("İtalya", "Italy"));
    for (String trWord : new String[] {"ilan", "iman", "indi", "integral", "idol", "idea"}) {
      boolean hasProp = morphology.analyze(trWord).getAnalysisResults().stream()
          .anyMatch(sa -> sa.isKnownLexical()
              && sa.getDictionaryItem().secondaryPos == SecondaryPos.ProperNoun);
      Assert.assertFalse("Unexpected ProperNoun collision on: " + trWord, hasProp);
    }
  }

  @Test
  public void deletedLeaksTyposCollisionsAndGhostsShouldBeAbsent() {
    String[] removedIds = {
        // Abbreviations collisions
        "Bios_Noun_Prop", "Fast_Noun_Prop", "Fsek_Noun_Prop", "Jpeg_Noun_Prop",
        "Kitt_Noun_Prop", "Opec_Noun_Prop", "Rtük_Noun_Prop", "Tobb_Noun_Prop",
        "Tpao_Noun_Prop", "Wifi_Noun_Prop", "Iban_Noun_Prop", "Izban_Noun_Prop",
        // ASCII / proper.dict duplicates
        "Ipad_Noun_Prop", "Iphone_Noun_Prop", "Istanbul_Noun_Prop", "Italya_Noun_Prop",
        "Isviçre_Noun_Prop", "Irlanda_Noun_Prop", "Islahiye_Noun_Prop",
        // Dotless-ı corruptions
        "Voıp_Noun_Prop", "Nvıdıa_Noun_Prop", "Hyundaı_Noun_Prop", "Madrıd_Noun_Prop",
        "Nokıa_Noun_Prop", "Sıvas_Noun_Prop", "Isıs_Noun_Prop", "Mılf_Noun_Prop",
        // Glued ghosts, contractions, multi-word
        "Angelesı_Noun_Prop", "Thyden_Noun_Prop", "Devlethastanesi_Noun_Prop",
        "Srilanka_Noun_Prop", "Cant_Noun_Prop", "Dont_Noun_Prop", "Mcdonalds_Noun_Prop",
        // Blatant typos & leaks & profanity
        "Galatasary_Noun_Prop", "Türkye_Noun_Prop", "Avusturalya_Noun_Prop",
        "About_Noun_Prop", "Through_Noun_Prop", "Bizde_Noun_Prop", "Belki_Noun_Prop",
        "Fuck_Noun_Prop", "Pussy_Noun_Prop", "Cock_Noun_Prop",
    };
    for (String id : removedIds) {
      Assert.assertNull("Expected deleted item to be absent: " + id, lexicon.getItemById(id));
    }
  }

  @Test
  public void turkeyCompoundDistrictsInProperFromCorpusShouldHaveNounConsInsertN() {
    String[] districts = {
        "Beylikdüzü", "Dilovası", "Döşemealtı", "Dulkadiroğlu",
        "İpekyolu", "Konyaaltı", "Nişantaşı", "Odunpazarı"
    };
    for (String district : districts) {
      DictionaryItem item = lexicon.getItemById(district + "_Noun_Prop");
      Assert.assertNotNull("Expected ProperNoun entry for " + district, item);
      Assert.assertTrue(
          "Expected NounConsInsert_n on " + district,
          item.hasAttribute(RootAttribute.NounConsInsert_n));
    }
  }
}
