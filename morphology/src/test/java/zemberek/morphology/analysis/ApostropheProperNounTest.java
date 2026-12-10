package zemberek.morphology.analysis;

import java.util.List;
import java.util.stream.Collectors;
import org.junit.Assert;
import org.junit.BeforeClass;
import org.junit.Test;
import zemberek.core.turkish.SecondaryPos;
import zemberek.morphology.TurkishMorphology;

public class ApostropheProperNounTest extends AnalyzerTestBase {

  private static TurkishMorphology defaultMorphology;

  @BeforeClass
  public static void setUpClass() {
    defaultMorphology = TurkishMorphology.createWithDefaults();
  }

  @Test
  public void capitalizedCommonNounWithApostropheGetsProperNoun() {
    Assert.assertTrue(hasProperNoun(defaultMorphology.analyze("Kaya'nın"), "Kaya"));
    Assert.assertTrue(hasProperNoun(defaultMorphology.analyze("Deniz'in"), "Deniz"));
    Assert.assertTrue(hasProperNoun(defaultMorphology.analyze("Savaş'a"), "Savaş"));
    Assert.assertTrue(hasProperNoun(defaultMorphology.analyze("Barış'ın"), "Barış"));
    Assert.assertTrue(hasProperNoun(defaultMorphology.analyze("Çiçek'ten"), "Çiçek"));

    // Common noun analyses remain present alongside ProperNoun.
    Assert.assertTrue(hasMatch(defaultMorphology.analyze("Kaya'nın"), "kaya", "Noun + A3sg + Gen"));
    Assert.assertTrue(hasMatch(defaultMorphology.analyze("Savaş'a"), "savaş", "Noun + A3sg + Dat"));

    // Lowercase words with apostrophes do not synthesize ProperNoun.
    Assert.assertFalse(hasProperNoun(defaultMorphology.analyze("kaya'nın"), "Kaya"));

    // Inflected P3sg compound heads do not synthesize bogus ProperNoun lemmas.
    Assert.assertFalse(hasProperNoun(defaultMorphology.analyze("Hastanesi'ne"), "Hastanesi"));
    Assert.assertFalse(hasProperNoun(defaultMorphology.analyze("Müdürlüğü'ne"), "Müdürlüğü"));

    // Known ProperNouns in proper.dict are not duplicated.
    List<SingleAnalysis> ankara =
        defaultMorphology.analyze("Ankara'ya").getAnalysisResults().stream()
            .filter(
                a ->
                    a.getDictionaryItem().secondaryPos == SecondaryPos.ProperNoun
                        && formatLexicalSequence(a).endsWith("Noun + A3sg + Dat"))
            .collect(Collectors.toList());
    Assert.assertEquals(1, ankara.size());
  }

  @Test
  public void alphanumericAndSuperscriptApostropheEntriesParseLexically() {
    TurkishMorphology noOov = TurkishMorphology.builder()
        .useDefaultLexicon()
        .disableUnidentifiedTokenAnalyzer()
        .build();

    assertLexicalApostropheCases(noOov, SecondaryPos.Abbreviation, new String[][] {
        {"F16'lar", "F16", "Noun + A3pl"},
        {"G20'ye", "G20", "Noun + A3sg + Dat"},
        {"CO2'nin", "CO2", "Noun + A3sg + Gen"},
        {"A4'e", "A4", "Noun + A3sg + Dat"},
        {"PS4'ün", "Ps4", "Noun + A3sg + Gen"},
        {"H1N1'in", "H1n1", "Noun + A3sg + Gen"},
        {"MP3'ü", "Mp3", "Noun + A3sg + Acc"},
        {"A101'de", "A101", "Noun + A3sg + Loc"},
        {"m²'ye", "m²", "Noun + A3sg + Dat"},
        {"km²'lik", "km²", "Noun + A3sg + Ness + Noun + A3sg"},
        {"cm²'de", "cm²", "Noun + A3sg + Loc"}
    });

    assertLexicalApostropheCases(noOov, SecondaryPos.ProperNoun, new String[][] {
        {"Formula1'de", "Formula1", "Noun + A3sg + Loc"},
        {"Cine5'te", "Cine5", "Noun + A3sg + Loc"},
        {"Mazda3'ün", "Mazda3", "Noun + A3sg + Gen"},
        {"Moto2'ye", "Moto2", "Noun + A3sg + Dat"},
        {"Playstation3'ün", "Playstation3", "Noun + A3sg + Gen"},
        {"Baby2go'ya", "Baby2go", "Noun + A3sg + Dat"}
    });

    // Default mode (with UnidentifiedTokenAnalyzer enabled) should also return non-runtime lexical parses
    Assert.assertTrue(hasKnownLexicalPos(defaultMorphology.analyze("F16'lar"), SecondaryPos.Abbreviation));
    Assert.assertTrue(hasKnownLexicalPos(defaultMorphology.analyze("m²'ye"), SecondaryPos.Abbreviation));
    Assert.assertTrue(hasKnownLexicalPos(defaultMorphology.analyze("Formula1'de"), SecondaryPos.ProperNoun));
  }

  private void assertLexicalApostropheCases(
      TurkishMorphology morph, SecondaryPos pos, String[][] cases) {
    for (String[] tc : cases) {
      WordAnalysis wa = morph.analyze(tc[0]);
      boolean matched = wa.getAnalysisResults().stream().anyMatch(
          a -> a.isKnownLexical()
              && a.getDictionaryItem().secondaryPos == pos
              && a.getDictionaryItem().lemma.equals(tc[1])
              && formatLexicalSequence(a).endsWith(tc[2]));
      Assert.assertTrue(
          "Expected lexical " + pos + " parse (" + tc[1] + ", " + tc[2] + ") for: " + tc[0]
              + ", got: " + wa.getAnalysisResults(),
          matched);
    }
  }

  private boolean hasKnownLexicalPos(WordAnalysis analysis, SecondaryPos pos) {
    return analysis.getAnalysisResults().stream()
        .anyMatch(a -> a.isKnownLexical() && a.getDictionaryItem().secondaryPos == pos);
  }

  private boolean hasMatch(WordAnalysis analysis, String lemma, String lexicalTail) {
    return analysis.getAnalysisResults().stream()
        .anyMatch(
            a ->
                a.getDictionaryItem().lemma.equals(lemma)
                    && formatLexicalSequence(a).endsWith(lexicalTail));
  }

  private boolean hasProperNoun(WordAnalysis analysis, String lemma) {
    return analysis.getAnalysisResults().stream()
        .anyMatch(
            a ->
                a.getDictionaryItem().secondaryPos == SecondaryPos.ProperNoun
                    && a.getDictionaryItem().lemma.equals(lemma));
  }
}
