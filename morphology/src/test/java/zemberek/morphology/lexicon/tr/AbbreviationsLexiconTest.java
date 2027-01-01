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
}
