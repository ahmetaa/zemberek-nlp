package zemberek.morphology.lexicon.tr;

import org.junit.Assert;
import org.junit.BeforeClass;
import org.junit.Test;
import zemberek.core.turkish.PrimaryPos;
import zemberek.core.turkish.RootAttribute;
import zemberek.core.turkish.SecondaryPos;
import zemberek.morphology.TurkishMorphology;
import zemberek.morphology.lexicon.DictionaryItem;
import zemberek.morphology.lexicon.RootLexicon;

public class ProperDictLexiconTest {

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
  public void voicingProperNounsShouldVoice() {
    String[][] pairs = {
        {"Türkoloğu", "Türkolog"},
        {"Sümeroloğu", "Sümerolog"},
        {"Hititoloğu", "Hititolog"},
        {"Balkanoloğu", "Balkanolog"},
        {"Hindoloğu", "Hindolog"},
        {"Romanoloğu", "Romanolog"},
        {"Sinoloğu", "Sinolog"},
        {"Germanistiği", "Germanistik"},
        {"Helenistiği", "Helenistik"},
        {"Arabistiği", "Arabistik"},
        {"Slavistiği", "Slavistik"},
        {"İranistiği", "İranistik"},
        {"İslavistiği", "İslavistik"},
        {"Mongolistiği", "Mongolistik"},
        {"Yörüğü", "Yörük"},
        {"Katoliği", "Katolik"},
        {"Bolşeviği", "Bolşevik"},
        {"Menşeviği", "Menşevik"},
        {"Platoniği", "Platonik"},
        {"Sırbı", "Sırp"},
        {"Kürdü", "Kürt"},
        {"Mehmetçiği", "Mehmetçik"},
        {"Âdemciliği", "Âdemcilik"},
    };
    for (String[] pair : pairs) {
      Assert.assertTrue(
          "Expected lexical voiced ProperNoun parse for " + pair[0],
          hasLexicalProper(pair[0], pair[1]));
    }
    // Arnavutluk keeps country-name apostrophe parsing while Arnavutluğa still parses via Arnavut+Ness
    Assert.assertTrue(hasLexicalProper("Arnavutluk'a", "Arnavutluk"));
    Assert.assertTrue(hasLexicalProper("Arnavutluk'un", "Arnavutluk"));
    Assert.assertTrue(hasLexicalProper("Arnavutluğa", "Arnavut"));
  }

  @Test
  public void inverseHarmonyProperNounsShouldTakeFrontSuffixes() {
    String[][] pairs = {
        {"Deccal'e", "Deccal"},
        {"Deccal'in", "Deccal"},
        {"Termal'e", "Termal"},
        {"Termal'de", "Termal"},
        {"Zühal'e", "Zühal"},
        {"Zühal'in", "Zühal"},
        {"Zülcelâl'e", "Zülcelâl"},
        {"Zülcelâl'in", "Zülcelâl"},
    };
    for (String[] pair : pairs) {
      Assert.assertTrue(
          "Expected front-harmony lexical ProperNoun parse for " + pair[0],
          hasLexicalProper(pair[0], pair[1]));
    }
  }

  @Test
  public void lowercaseBrandNamesShouldLoadAsLocaleEnProperNouns() {
    for (String lemma : new String[]{"iOS", "iPad", "iPhone"}) {
      DictionaryItem item = lexicon.getItemById(lemma + "_Noun_Prop");
      Assert.assertNotNull("Expected ProperNoun entry for " + lemma, item);
      Assert.assertTrue(
          "Expected LocaleEn attribute on " + lemma,
          item.hasAttribute(RootAttribute.LocaleEn));
    }
    Assert.assertTrue(hasLexicalProper("iOS'ta", "iOS"));
    Assert.assertTrue(hasLexicalProper("iPad'in", "iPad"));
    Assert.assertTrue(hasLexicalProper("iPhone'un", "iPhone"));
    Assert.assertTrue(hasLexicalProper("İPHONE'UN", "iPhone"));
  }

  @Test
  public void avrupaiCircumflexRefShouldBeAdjProp() {
    DictionaryItem item = lexicon.getItemById("Avrupaî_Adj_Prop");
    Assert.assertNotNull("Expected Avrupaî_Adj_Prop in lexicon", item);
    Assert.assertEquals(PrimaryPos.Adjective, item.primaryPos);
    Assert.assertEquals(SecondaryPos.ProperNoun, item.secondaryPos);
    Assert.assertNotNull(item.getReferenceItem());
    Assert.assertEquals("Avrupai_Adj_Prop", item.getReferenceItem().id);
    Assert.assertNull(lexicon.getItemById("Avrupaî_Noun_Prop"));
  }

  @Test
  public void untaggedCompoundPlaceNamesShouldHaveNounConsInsertN() {
    String[] places = {
        "Adapazarı", "Akdağmadeni", "Altınözü", "Arıkovanı", "Beylerbeyi",
        "Beyoğlu", "Beypazarı", "Demirözü", "Güneybalığı", "Köroğlu",
        "Rumeli", "Samanuğrusu", "Samanyolu", "Tepebaşı", "Tunceli"
    };
    for (String place : places) {
      DictionaryItem item = lexicon.getItemById(place + "_Noun_Prop");
      Assert.assertNotNull("Expected ProperNoun entry for " + place, item);
      Assert.assertTrue(
          "Expected NounConsInsert_n on " + place,
          item.hasAttribute(RootAttribute.NounConsInsert_n));
    }
  }

  @Test
  public void lapsekiCircumflexAndPromotedTurkeyDistrictsShouldResolve() {
    Assert.assertTrue(hasLexicalProper("Lâpseki", "Lâpseki"));
    Assert.assertTrue(hasLexicalProper("Lapseki", "Lâpseki"));
    Assert.assertTrue(hasLexicalProper("Lâpseki'de", "Lâpseki"));
    Assert.assertTrue(hasLexicalProper("Lapseki'de", "Lâpseki"));

    String[][] districtForms = {
        {"Karadenizereğli'de", "Karadenizereğli"},
        {"Didim'e", "Didim"},
        {"Darıca'da", "Darıca"},
        {"Derince'ye", "Derince"},
        {"Kapaklı'da", "Kapaklı"},
        {"Kilimli'ye", "Kilimli"},
        {"Haliliye'de", "Haliliye"},
        {"Eyyübiye'ye", "Eyyübiye"},
        {"Bağlar'da", "Bağlar"},
        {"Toroslar'a", "Toroslar"},
        {"Defne'ye", "Defne"},
        {"Menteşe'de", "Menteşe"},
        {"Efeler'de", "Efeler"},
        {"Şehzadeler'e", "Şehzadeler"},
        {"Karabağlar'da", "Karabağlar"},
        {"Bayraklı'ya", "Bayraklı"},
        {"Karesi'de", "Karesi"},
        {"Erenler'de", "Erenler"},
    };
    for (String[] pair : districtForms) {
      Assert.assertTrue(
          "Expected lexical ProperNoun parse for promoted district " + pair[0],
          hasLexicalProper(pair[0], pair[1]));
    }
  }
}
