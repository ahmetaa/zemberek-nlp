package zemberek.morphology.lexicon.tr;

import org.junit.Assert;
import org.junit.BeforeClass;
import org.junit.Test;
import zemberek.core.turkish.RootAttribute;
import zemberek.morphology.TurkishMorphology;
import zemberek.morphology.lexicon.RootLexicon;

public class MasterDictLexiconTest {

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
  public void voicingAndNoVoicingFixesShouldHold() {
    // Missing NoVoicing (-t, -k, -p, -ç, -nk/-og)
    Assert.assertTrue(hasLexicalLemma("müsteşriki", "müsteşrik"));
    Assert.assertFalse(hasLexicalLemma("müsteşriği", "müsteşrik"));
    Assert.assertTrue(hasLexicalLemma("laiki", "laik"));
    Assert.assertFalse(hasLexicalLemma("laiği", "laik"));
    Assert.assertTrue(hasLexicalLemma("opakı", "opak"));
    Assert.assertFalse(hasLexicalLemma("opağı", "opak"));
    Assert.assertTrue(hasLexicalLemma("handikapı", "handikap"));
    Assert.assertFalse(hasLexicalLemma("handikabı", "handikap"));
    Assert.assertTrue(hasLexicalLemma("frangı", "frank"));
    Assert.assertFalse(hasLexicalLemma("frankı", "frank"));
    Assert.assertTrue(hasLexicalLemma("ayırdında", "ayırt"));
    Assert.assertTrue(hasLexicalLemma("ağıdı", "ağıt"));
    Assert.assertTrue(hasLexicalLemma("marmelâdı", "marmelât"));
    Assert.assertTrue(hasLexicalLemma("mujiği", "mujik"));
    Assert.assertTrue(hasLexicalLemma("drogu", "drog"));
    Assert.assertFalse(hasLexicalLemma("droğu", "drog"));
    Assert.assertTrue(hasLexicalLemma("beyti", "beyit"));
    Assert.assertFalse(hasLexicalLemma("beydi", "beyit"));
    Assert.assertTrue(hasLexicalLemma("rabtı", "rabıt"));
    Assert.assertFalse(hasLexicalLemma("rabdı", "rabıt"));
    Assert.assertTrue(hasLexicalLemma("kastı", "kasıt"));
    Assert.assertTrue(hasLexicalLemma("zabtı", "zabıt"));
    Assert.assertTrue(hasLexicalLemma("metruku", "metruk"));
    Assert.assertTrue(hasLexicalLemma("metrûku", "metrûk"));
    Assert.assertFalse(hasLexicalLemma("metrûkü", "metrûk"));

    // Wrong NoVoicing removed
    Assert.assertTrue(hasLexicalLemma("toksiği", "toksik"));
    Assert.assertTrue(hasLexicalLemma("despotiği", "despotik"));
    Assert.assertTrue(hasLexicalLemma("kategoriği", "kategorik"));
    Assert.assertTrue(hasLexicalLemma("muzdaribi", "muzdarip"));
    Assert.assertTrue(hasLexicalLemma("endoskobu", "endoskop"));
    Assert.assertTrue(hasLexicalLemma("aşığı", "aşık"));
    Assert.assertFalse(hasLexicalLemma("aşıkı", "aşık"));
    Assert.assertFalse(hasLexicalLemma("âşıkı", "âşık"));

    // Missing Voicing & Wrong Voicing
    Assert.assertTrue(hasLexicalLemma("buçuğu", "buçuk"));
    Assert.assertTrue(hasLexicalLemma("merdi", "mert"));
    Assert.assertTrue(hasLexicalLemma("cehdi", "ceht"));
    Assert.assertTrue(hasLexicalLemma("seti", "set"));
    Assert.assertTrue(hasLexicalLemma("seddi", "set"));
    Assert.assertTrue(hasLexicalLemma("kliği", "klik"));
    Assert.assertFalse(hasLexicalLemma("kliki", "klik"));
    Assert.assertTrue(hasLexicalLemma("kalbi", "kalp"));
    Assert.assertFalse(hasLexicalLemma("kalbı", "kalp"));
  }

  @Test
  public void inverseHarmonyDoublingAndLastVowelDropFixesShouldHold() {
    // Missing InverseHarmony
    Assert.assertTrue(hasLexicalLemma("hasbihâli", "hasbihâl"));
    Assert.assertTrue(hasLexicalLemma("lisanıhâli", "lisanıhâl"));
    Assert.assertTrue(hasLexicalLemma("hilafıhakikati", "hilafıhakikat"));
    Assert.assertTrue(hasLexicalLemma("erkânıharbi", "erkânıharp"));
    Assert.assertTrue(hasLexicalLemma("sekteikalbi", "sekteikalp"));
    Assert.assertTrue(hasLexicalLemma("serhaddi", "serhat"));
    Assert.assertTrue(hasLexicalLemma("zülfüyâre", "zülfüyâr"));
    Assert.assertTrue(hasLexicalLemma("optimali", "optimal"));
    Assert.assertTrue(hasLexicalLemma("desimali", "desimal"));
    Assert.assertTrue(hasLexicalLemma("virali", "viral"));
    Assert.assertTrue(hasLexicalLemma("oligopolü", "oligopol"));
    Assert.assertTrue(hasLexicalLemma("diyastolü", "diyastol"));
    Assert.assertTrue(hasLexicalLemma("mahlulü", "mahlul"));
    Assert.assertTrue(hasLexicalLemma("hululü", "hulul"));

    // Wrong InverseHarmony
    Assert.assertTrue(hasLexicalLemma("istihracı", "istihraç"));
    Assert.assertFalse(hasLexicalLemma("istihraçi", "istihraç"));
    Assert.assertTrue(hasLexicalLemma("pırnalı", "pırnal"));
    Assert.assertFalse(hasLexicalLemma("pırnali", "pırnal"));
    Assert.assertFalse(hasLexicalLemma("analiz", "anal"));
    Assert.assertFalse(hasLexicalLemma("adler", "ad"));
    Assert.assertFalse(hasLexicalLemma("hakler", "hak"));
    Assert.assertFalse(hasLexicalLemma("katler", "kat"));

    // Missing / Wrong Doubling
    Assert.assertTrue(hasLexicalLemma("müstahakkı", "müstahak"));
    Assert.assertTrue(hasLexicalLemma("meşihati", "meşihat"));
    Assert.assertFalse(hasLexicalLemma("meşihattini", "meşihat"));
    Assert.assertFalse(lexicon.getItemById("meşihat_Noun").hasAttribute(RootAttribute.Doubling));

    // Missing / Wrong LastVowelDrop
    Assert.assertTrue(hasLexicalLemma("büyükşehri", "büyükşehir"));
    Assert.assertTrue(hasLexicalLemma("rehni", "rehin"));
    Assert.assertTrue(hasLexicalLemma("mehli", "mehil"));
    Assert.assertTrue(hasLexicalLemma("rızkı", "rızık"));
    Assert.assertFalse(hasLexicalLemma("rızğı", "rızık"));
    Assert.assertTrue(hasLexicalLemma("hıfzı", "hıfız"));
    Assert.assertTrue(hasLexicalLemma("vahidi", "vahit"));
    Assert.assertFalse(hasLexicalLemma("vahdi", "vahit"));
    Assert.assertTrue(hasLexicalLemma("varidi", "varit"));
    Assert.assertTrue(hasLexicalLemma("vâkıfı", "vâkıf"));
    Assert.assertTrue(hasLexicalLemma("beziri", "bezir"));
    // nakış accepts both dropped and non-dropped forms without bare duplication
    Assert.assertTrue(hasLexicalLemma("nakşı", "nakış"));
    Assert.assertTrue(hasLexicalLemma("nakışı", "nakış"));
    long bareNakis = morphology.analyze("nakış").getAnalysisResults().stream()
        .filter(a -> "nakış".equals(a.getDictionaryItem().lemma))
        .count();
    Assert.assertEquals(1L, bareNakis);
  }

  @Test
  public void foreignLoansPronounsAndDeletedArtifactsShouldHold() {
    // Missing [Pr:...] foreign loans
    Assert.assertTrue(hasLexicalLemma("anchormane", "anchorman"));
    Assert.assertTrue(hasLexicalLemma("anchormanin", "anchorman"));
    Assert.assertTrue(hasLexicalLemma("chatte", "chat"));
    Assert.assertTrue(hasLexicalLemma("mouseu", "mouse"));
    Assert.assertTrue(hasLexicalLemma("liposuctionı", "liposuction"));
    Assert.assertTrue(hasLexicalLemma("pH'ı", "pH"));
    Assert.assertTrue(hasLexicalLemma("pH'ta", "pH"));
    Assert.assertTrue(hasLexicalLemma("stand-by'a", "stand-by"));

    // Fixed Quant pronouns & added master entries
    Assert.assertNotNull(lexicon.getItemById("umum_Pron_Quant"));
    Assert.assertNotNull(lexicon.getItemById("içeri_Postp_PCAbl"));
    Assert.assertTrue(hasLexicalLemma("yapıştırıcısı", "yapıştırıcı"));

    // Dead pronouns and artifacts removed
    for (String removedId : new String[]{
        "topu_Pron_Quant", "âlem_Pron", "bazısı_Pron", "birileri_Pron", "cümle_Pron_Quant",
        "çokları_Pron_Quant", "kâinat_Pron", "kimisi_Pron", "öz_Pron",
        "balığıgiller_Noun", "çiçeğigiller_Noun", "otugiller_Noun", "sarmaşığıgiller_Noun",
        "minerolog_Noun", "müşteşrik_Noun", "buçukar_Num_Dist", "buçukuncu_Num_Ord",
        "kalp_Noun_1", "ad_Noun_1", "hak_Noun_1", "kat_Noun_1", "âşık_Noun_1"
    }) {
      Assert.assertNull("Expected removed entry to be absent: " + removedId, lexicon.getItemById(removedId));
    }
  }
}
