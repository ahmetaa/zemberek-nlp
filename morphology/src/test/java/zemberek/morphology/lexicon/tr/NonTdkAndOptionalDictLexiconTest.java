package zemberek.morphology.lexicon.tr;

import java.io.IOException;
import org.junit.Assert;
import org.junit.BeforeClass;
import org.junit.Test;
import zemberek.core.turkish.PrimaryPos;
import zemberek.core.turkish.RootAttribute;
import zemberek.morphology.TurkishMorphology;
import zemberek.morphology.lexicon.DictionaryItem;
import zemberek.morphology.lexicon.RootLexicon;

public class NonTdkAndOptionalDictLexiconTest {

  private static TurkishMorphology morphology;
  private static RootLexicon lexicon;

  @BeforeClass
  public static void setUp() {
    morphology = TurkishMorphology.createWithDefaults();
    lexicon = morphology.getLexicon();
  }

  private static boolean hasLexicalLemma(String word, String lemma) {
    return morphology.analyze(word).getAnalysisResults().stream()
        .anyMatch(sa -> sa.isKnownLexical() && lemma.equals(sa.getDictionaryItem().lemma));
  }

  @Test
  public void nonTdkVoicingAndNoVoicingFixesShouldHold() {
    // Missing NoVoicing fixes
    Assert.assertTrue(hasLexicalLemma("ethernetin", "ethernet"));
    Assert.assertFalse(hasLexicalLemma("ethernedin", "ethernet"));
    Assert.assertTrue(hasLexicalLemma("otopilotu", "otopilot"));
    Assert.assertFalse(hasLexicalLemma("otopilodu", "otopilot"));
    Assert.assertTrue(hasLexicalLemma("fenotipi", "fenotip"));
    Assert.assertFalse(hasLexicalLemma("fenotibi", "fenotip"));
    Assert.assertTrue(hasLexicalLemma("öneki", "önek"));
    Assert.assertFalse(hasLexicalLemma("öneği", "önek"));
    Assert.assertTrue(hasLexicalLemma("soneki", "sonek"));
    Assert.assertTrue(hasLexicalLemma("pnömokoku", "pnömokok"));
    Assert.assertTrue(hasLexicalLemma("hiperlinki", "hiperlink"));
    Assert.assertTrue(hasLexicalLemma("zırzopu", "zırzop"));

    // Wrong NoVoicing removed on psikotik
    Assert.assertTrue(hasLexicalLemma("psikotiği", "psikotik"));

    // Missing Voicing added on klüp
    Assert.assertTrue(hasLexicalLemma("klübü", "klüp"));
  }

  @Test
  public void nonTdkInverseHarmonyDoublingLastVowelDropAndPrFixesShouldHold() {
    // InverseHarmony & dual stem variants / additions
    Assert.assertTrue(hasLexicalLemma("entegrali", "entegral"));
    Assert.assertTrue(hasLexicalLemma("fraktali", "fraktal"));
    Assert.assertTrue(hasLexicalLemma("yarıfinali", "yarıfinal"));
    Assert.assertTrue(hasLexicalLemma("izotermali", "izotermal"));
    Assert.assertTrue(hasLexicalLemma("zenaati", "zenaat"));
    Assert.assertTrue(hasLexicalLemma("düopolü", "düopol"));
    Assert.assertFalse(hasLexicalLemma("adrenalin", "adrenal"));
    Assert.assertTrue(hasLexicalLemma("adrenalın", "adrenal"));
    Assert.assertTrue(hasLexicalLemma("emlaki", "emlak"));
    Assert.assertTrue(hasLexicalLemma("emlakı", "emlak"));
    Assert.assertTrue(hasLexicalLemma("müteahhidi", "müteahhit"));
    Assert.assertTrue(hasLexicalLemma("müteahhiti", "müteahhit"));
    Assert.assertTrue(hasLexicalLemma("büyükşehrin", "büyükşehir"));
    Assert.assertTrue(hasLexicalLemma("büyükşehirin", "büyükşehir"));
    for (String dualLemma : new String[] {"emlak", "müteahhit", "büyükşehir"}) {
      long bareCount = morphology.analyze(dualLemma).getAnalysisResults().stream()
          .filter(a -> dualLemma.equals(a.getDictionaryItem().lemma))
          .count();
      Assert.assertEquals("Expected single deduplicated bare parse for " + dualLemma, 1L, bareCount);
    }
    Assert.assertTrue(hasLexicalLemma("İçişleri", "içişleri"));
    Assert.assertNotNull(lexicon.getItemById("yanısıra_Postp_PCGen"));

    // Doubling + NoVoicing
    Assert.assertTrue(hasLexicalLemma("anahattı", "anahat"));
    Assert.assertFalse(hasLexicalLemma("anahadı", "anahat"));
    Assert.assertTrue(hasLexicalLemma("dışhattı", "dışhat"));
    Assert.assertTrue(hasLexicalLemma("içhattı", "içhat"));

    // LastVowelDrop
    Assert.assertTrue(hasLexicalLemma("anafikri", "anafikir"));
    Assert.assertTrue(hasLexicalLemma("önbeyni", "önbeyin"));
    Assert.assertTrue(hasLexicalLemma("önkaydı", "önkayıt"));
    Assert.assertTrue(hasLexicalLemma("kargaburnu", "kargaburun"));

    // Missing [Pr:...]
    Assert.assertTrue(hasLexicalLemma("alzheimerı", "alzheimer"));
    Assert.assertTrue(hasLexicalLemma("bruncha", "brunch"));
    Assert.assertTrue(hasLexicalLemma("fahrenheita", "fahrenheit"));
    Assert.assertFalse(hasLexicalLemma("fahrenheida", "fahrenheit"));
    Assert.assertTrue(hasLexicalLemma("softballü", "softball"));
    Assert.assertTrue(hasLexicalLemma("traderı", "trader"));

    // Missing LocaleEn
    Assert.assertTrue(hasLexicalLemma("BLOCKCHAIN'de", "blockchain"));
    Assert.assertTrue(hasLexicalLemma("BITCOIN'in", "bitcoin"));
    Assert.assertTrue(hasLexicalLemma("SELFIE'si", "selfie"));
    Assert.assertTrue(hasLexicalLemma("FINTECH'te", "fintech"));
  }

  @Test
  public void nonTdkFalseCompoundPosInvertedRefAndDeletionsShouldHold() {
    // False CompoundP3sg removed
    Assert.assertTrue(hasLexicalLemma("tamsayılar", "tamsayı"));
    Assert.assertTrue(hasLexicalLemma("altdiziler", "altdizi"));
    Assert.assertTrue(hasLexicalLemma("öntakılar", "öntakı"));
    DictionaryItem netameli = lexicon.getItemById("netameli_Adj");
    Assert.assertNotNull(netameli);
    Assert.assertFalse(netameli.hasAttribute(RootAttribute.CompoundP3sg));
    Assert.assertNull(lexicon.getItemById("netameli_Noun"));

    // Inverted Ref fixed
    DictionaryItem tipograf = lexicon.getItemById("tipograf_Noun");
    DictionaryItem tipografG = lexicon.getItemById("tipoğraf_Noun");
    Assert.assertNotNull(tipograf);
    Assert.assertNull(tipograf.getReferenceItem());
    Assert.assertNotNull(tipografG);
    Assert.assertNotNull(tipografG.getReferenceItem());
    Assert.assertEquals("tipograf_Noun", tipografG.getReferenceItem().id);

    // Wrong POS standalone fixed
    Assert.assertEquals(PrimaryPos.Interjection, lexicon.getItemById("allahaısmarladık_Interj").primaryPos);
    Assert.assertEquals(PrimaryPos.Interjection, lexicon.getItemById("aşkolsun_Interj").primaryPos);
    Assert.assertEquals(PrimaryPos.Adverb, lexicon.getItemById("kavlen_Adv").primaryPos);
    Assert.assertEquals(PrimaryPos.Adverb, lexicon.getItemById("takdiren_Adv").primaryPos);
    Assert.assertEquals(PrimaryPos.Adverb, lexicon.getItemById("itirazen_Adv").primaryPos);
    Assert.assertNull(lexicon.getItemById("tabiyete_Noun"));

    // Duplicating non-nouns and truncated verb stems deleted as Noun
    for (String removedId : new String[]{
        "apartopar_Noun", "ardarda_Noun", "bininci_Noun", "iken_Noun",
        "herzaman_Noun", "yoo_Noun", "veresiye_Noun",
        "antrepola_Noun", "azlol_Noun", "dergile_Noun", "fetheyle_Noun", "yumur_Noun"
    }) {
      Assert.assertNull("Expected bogus Noun entry to be removed: " + removedId, lexicon.getItemById(removedId));
    }
  }

  @Test
  public void tdkObsoleteAndInformalDictsShouldLoadCleanlyWithHighFixes() throws IOException {
    RootLexicon obsoleteLexicon = TurkishDictionaryLoader.loadFromResources("tr/tdk-obsolete.dict");
    DictionaryItem hadisat = obsoleteLexicon.getItemById("hâdisat_Noun");
    Assert.assertNotNull(hadisat);
    Assert.assertTrue(hadisat.hasAttribute(RootAttribute.ImplicitPlural));

    RootLexicon informalLexicon = TurkishDictionaryLoader.loadFromResources(
        "tr/master-dictionary.dict",
        "tr/informal.dict");
    DictionaryItem afedersin = informalLexicon.getItemById("afedersin_Interj");
    Assert.assertNotNull(afedersin);
    DictionaryItem agirsiklet = informalLexicon.getItemById("ağırsıklet_Noun");
    Assert.assertNotNull(agirsiklet);
    Assert.assertTrue(agirsiklet.hasAttribute(RootAttribute.NoVoicing));
  }
}
