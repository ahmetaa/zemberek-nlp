package zemberek.morphology.lexicon.tr;

import org.junit.Assert;
import org.junit.Test;
import zemberek.core.turkish.RootAttribute;
import zemberek.core.turkish.SecondaryPos;
import zemberek.morphology.TurkishMorphology;
import zemberek.morphology.lexicon.DictionaryItem;

public class PersonNamesLexiconTest {

  @Test
  public void personNamesInverseHarmonyAndCleanup() {
    TurkishMorphology morph = TurkishMorphology.builder()
        .useDefaultLexicon()
        .disableUnidentifiedTokenAnalyzer()
        .build();

    // Representative -alp, -al, -at, -ul, -ak InverseHarmony names must take front dative -'e
    String[] frontDativeForms = {
        "Onuralp'e", "Tuncalp'e", "Nuralp'e", "Uğuralp'e", "Yavuzalp'e",
        "Hilâl'e", "Meral'e", "Zülal'e", "İclâl'e", "İkbâl'e", "Şevval'e", "Hayal'e",
        "Nebâhat'e", "Nezâhat'e", "Sabâhat'e", "Liyâkat'e", "Sadakat'e", "Semahat'e",
        "Makbul'e", "Makul'e", "Eflak'e"
    };
    for (String form : frontDativeForms) {
      boolean hasProper = morph.analyze(form).getAnalysisResults().stream()
          .anyMatch(sa -> sa.isKnownLexical()
              && sa.getDictionaryItem().secondaryPos == SecondaryPos.ProperNoun);
      Assert.assertTrue("Expected lexical ProperNoun parse for: " + form, hasProper);
    }

    // Compound -(s)I person names carry NounConsInsert_n
    for (String lemma : new String[] {
        "Aktürkoğlu", "Karaismailoğlu", "Gökyüzü", "İlbaşı",
        "Karçiçeği", "Pektaşı", "Tuğtaşı", "Uçbeyi", "Yabangülü"}) {
      boolean hasAttr = morph.getLexicon().getMatchingItems(lemma).stream()
          .anyMatch(item -> item.secondaryPos == SecondaryPos.ProperNoun
              && item.hasAttribute(RootAttribute.NounConsInsert_n));
      Assert.assertTrue("Expected NounConsInsert_n on: " + lemma, hasAttr);
    }

    // Removed spelling typos and sentence-initial common-noun collision "Seyahat" must not be ProperNoun
    for (String excluded : new String[] {"Kocyiğit", "Koksal", "Seyehât", "Tulün", "Seyahat"}) {
      boolean exists = morph.getLexicon().getMatchingItems(excluded).stream()
          .anyMatch(item -> item.secondaryPos == SecondaryPos.ProperNoun && item.lemma.equals(excluded));
      Assert.assertFalse("Excluded ProperNoun should not exist in lexicon: " + excluded, exists);
    }
    // Canonical forms remain present
    for (String canonical : new String[] {"Koçyiğit", "Köksal", "Tülün"}) {
      boolean exists = morph.getLexicon().getMatchingItems(canonical).stream()
          .anyMatch(item -> item.lemma.equals(canonical));
      Assert.assertTrue("Expected canonical lemma in lexicon: " + canonical, exists);
    }
  }
}
