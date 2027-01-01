package zemberek.morphology.lexicon.tr;

import org.junit.Assert;
import org.junit.Test;
import zemberek.core.turkish.RootAttribute;
import zemberek.core.turkish.SecondaryPos;
import zemberek.morphology.TurkishMorphology;
import zemberek.morphology.lexicon.DictionaryItem;

public class AbbreviationsLexiconTest {

  @Test
  public void abbreviationsPronunciationsLocaleEnAndTypoFixes() {
    TurkishMorphology morph = TurkishMorphology.builder()
        .useDefaultLexicon()
        .disableUnidentifiedTokenAnalyzer()
        .build();

    // Fixed explicit Pr: / typo entries
    DictionaryItem ipv6 = morph.getLexicon().getItemById("IPv6_Noun_Abbrv");
    Assert.assertNotNull(ipv6);
    Assert.assertEquals("aypivealtı", ipv6.pronunciation);
    Assert.assertTrue(ipv6.hasAttribute(RootAttribute.LocaleEn));
    Assert.assertNull(morph.getLexicon().getItemById("Ipv_Noun_Abbrv"));

    DictionaryItem h3n2 = morph.getLexicon().getItemById("H3n2_Noun_Abbrv");
    Assert.assertNotNull(h3n2);
    Assert.assertEquals("heüçneiki", h3n2.pronunciation);

    DictionaryItem win32 = morph.getLexicon().getItemById("Win32_Noun_Abbrv");
    Assert.assertNotNull(win32);
    Assert.assertEquals("vinotuziki", win32.pronunciation);
    Assert.assertTrue(win32.hasAttribute(RootAttribute.LocaleEn));

    Assert.assertNull(morph.getLexicon().getItemById("gmsh_Noun_Abbrv"));

    // Live lexical Abbreviation parses with corrected pronunciations and LocaleEn
    String[] validForms = {
        "AÖF'ye", "AOÇ'nin", "İİK'ye", "İİK'ya", "ÜAK'ye", "ÜAK'ya",
        "TOEFL'a", "IELTS'e", "IELTS'te", "ADSL'e", "ADSL'ye", "MSN'e", "MSN'ye",
        "HAARP'a", "UNFICYP'e", "Sync'e", "GHz'lik", "MHz'e", "Hz'e", "mol'e", "mol'ün",
        "SHÇEK'e", "CNNTürk'te", "Mynet'e", "TTNET'te",
        "FSEK'ye", "FSEK'ya", "FSEK'e", "FIGC'ye", "GSMH'ye", "GSMH'ya",
        "IBM'in", "IMF'nin", "IP'si", "IQ'su", "ISO'nun", "IEEE'nin", "IMDB'de", "ISBN'ye"
    };
    for (String form : validForms) {
      boolean hasAbbrv = morph.analyze(form).getAnalysisResults().stream()
          .anyMatch(sa -> sa.isKnownLexical()
              && sa.getDictionaryItem().secondaryPos == SecondaryPos.Abbreviation);
      Assert.assertTrue("Expected lexical Abbreviation parse for: " + form, hasAbbrv);
    }

    // Short Turkish words must not receive spurious LocaleEn Abbreviation parses, and bogus Iki/Il/Ilk are removed
    for (String removedId : new String[] {"Iki_Noun_Abbrv", "Il_Noun_Abbrv", "Ilk_Noun_Abbrv"}) {
      Assert.assertNull("Expected bogus abbreviation to be absent: " + removedId, morph.getLexicon().getItemById(removedId));
    }
    for (String trWord : new String[] {"iki", "il", "ilk", "ip", "it", "in", "iyi", "ile"}) {
      boolean hasAbbrv = morph.analyze(trWord).getAnalysisResults().stream()
          .anyMatch(sa -> sa.getDictionaryItem().secondaryPos == SecondaryPos.Abbreviation);
      Assert.assertFalse("Unexpected Abbreviation parse on Turkish word: " + trWord, hasAbbrv);
    }
  }

  @Test
  public void spuriousHarvestArtifactsRemovedAndShortNamesMigratedToProper() {
    TurkishMorphology morph = TurkishMorphology.builder()
        .useDefaultLexicon()
        .disableUnidentifiedTokenAnalyzer()
        .build();

    String[] removedAbbrvIds = {
        "Abe_Noun_Abbrv", "Aç_Noun_Abbrv", "Eee_Noun_Abbrv", "Mi_Noun_Abbrv", "Mu_Noun_Abbrv",
        "Ooo_Noun_Abbrv", "Tac_Noun_Abbrv", "Tıp_Noun_Abbrv", "Töbe_Noun_Abbrv", "Yaa_Noun_Abbrv",
        "Cb_Noun_Abbrv", "Ha_Noun_Abbrv", "Hu_Noun_Abbrv", "Ku_Noun_Abbrv", "Mv_Noun_Abbrv",
        "Cmylmz_Noun_Abbrv", "Fxtcr_Noun_Abbrv", "Jnrmnt_Noun_Abbrv", "Xx_Noun_Abbrv", "Xxx_Noun_Abbrv",
        "Cup_Noun_Abbrv", "If_Noun_Abbrv", "Inn_Noun_Abbrv", "Ivy_Noun_Abbrv", "Ray_Noun_Abbrv",
        "Las_Noun_Abbrv", "Los_Noun_Abbrv", "Sao_Noun_Abbrv", "Sri_Noun_Abbrv",
        "Joe_Noun_Abbrv", "Poe_Noun_Abbrv", "Löw_Noun_Abbrv", "Mao_Noun_Abbrv", "Xi_Noun_Abbrv",
        "Tümay_Noun_Abbrv", "Tümer_Noun_Abbrv"
    };
    for (String id : removedAbbrvIds) {
      Assert.assertNull("Expected spurious Abbrv entry to be absent: " + id, morph.getLexicon().getItemById(id));
    }

    // Everyday Turkish words/particles (and bare "tac") must not receive spurious Abbrv analyses
    for (String trWord : new String[] {"aç", "mi", "mu", "tıp", "tac", "ha", "hu", "abe", "le", "şe", "tu", "nev"}) {
      boolean hasAbbrv = morph.analyze(trWord).getAnalysisResults().stream()
          .anyMatch(sa -> sa.getDictionaryItem().secondaryPos == SecondaryPos.Abbreviation);
      Assert.assertFalse("Unexpected Abbreviation parse on Turkish word: " + trWord, hasAbbrv);
    }

    // Short foreign names with custom pronunciations/umlauts now resolve as ProperNoun, not Abbreviation
    String[][] migratedProperForms = {
        {"Joe'nun", "Joe"},
        {"Poe'nun", "Poe"},
        {"Xi'nin", "Xi"},
        {"Xu'nun", "Xu"},
        {"Löw'ün", "Löw"},
        {"Mao'nun", "Mao"},
        {"Ian'ın", "Ian"},
        {"İan'ın", "Ian"},
        {"Wii'de", "Wii"},
    };
    for (String[] pair : migratedProperForms) {
      boolean hasProper = morph.analyze(pair[0]).getAnalysisResults().stream()
          .anyMatch(sa -> sa.isKnownLexical()
              && sa.getDictionaryItem().secondaryPos == SecondaryPos.ProperNoun
              && pair[1].equals(sa.getDictionaryItem().lemma));
      Assert.assertTrue("Expected ProperNoun parse for migrated name: " + pair[0], hasProper);
    }
  }
}
