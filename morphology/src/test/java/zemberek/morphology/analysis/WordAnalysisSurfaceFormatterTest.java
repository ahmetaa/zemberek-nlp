package zemberek.morphology.analysis;

import static zemberek.morphology.analysis.WordAnalysisSurfaceFormatter.CaseType.*;

import org.junit.Assert;
import org.junit.Test;
import zemberek.core.turkish.PrimaryPos;
import zemberek.core.turkish.SecondaryPos;
import zemberek.morphology.TurkishMorphology;

public class WordAnalysisSurfaceFormatterTest {

  @Test
  public void formatNonProperNoun() {
    TurkishMorphology morphology = TurkishMorphology.builder()
        .disableCache()
        .setLexicon("elma", "kitap", "demek", "evet")
        .build();

    String[] inputs = {"elmadaki", "elma", "kitaplarımdan", "kitabımızsa", "diyebileceğimiz",
        "dedi", "evet"};

    WordAnalysisSurfaceFormatter formatter = new WordAnalysisSurfaceFormatter();

    for (String input : inputs) {
      WordAnalysis results = morphology.analyze(input);
      Assert.assertTrue("Expected analysis for " + input, results.analysisCount() > 0);
      for (SingleAnalysis result : results) {
        Assert.assertEquals(input, formatter.format(result, null));
        Assert.assertEquals(input, formatter.format(result, "'"));
      }
    }
  }

  @Test
  public void formatKnownProperNouns() {
    TurkishMorphology morphology = TurkishMorphology.builder()
        .disableCache()
        .setLexicon("Ankara", "Iphone [Pr:ayfon; A:LocaleEn]", "Google [Pr:gugıl]")
        .build();

    String[] inputs = {"ankarada", "iphoneumun", "googledan", "Iphone", "Google", "Googlesa"};
    String[] expected = {"Ankara'da", "Iphone'umun", "Google'dan", "Iphone", "Google", "Google'sa"};

    checkProper(morphology, inputs, expected, "'");
  }

  private void checkProper(
      TurkishMorphology morphology, String[] inputs, String[] expected, String apostrophe) {
    WordAnalysisSurfaceFormatter formatter = new WordAnalysisSurfaceFormatter();

    for (int i = 0; i < inputs.length; i++) {
      WordAnalysis results = morphology.analyze(inputs[i]);
      int matched = 0;
      for (SingleAnalysis result : results) {
        if (result.getDictionaryItem().secondaryPos == SecondaryPos.ProperNoun) {
          Assert.assertEquals(expected[i], formatter.format(result, apostrophe));
          matched++;
        }
      }
      Assert.assertTrue("Expected ProperNoun analysis for " + inputs[i], matched > 0);
    }
  }

  @Test
  public void formatKnownProperNounsNoQuote() {
    TurkishMorphology morphology = TurkishMorphology.builder()
        .disableCache()
        .setLexicon("Blah [A:NoQuote]").build();

    String[] inputs = {"blaha", "Blahta"};
    String[] expected = {"Blaha", "Blahta"};

    checkProper(morphology, inputs, expected, null);
    checkProper(morphology, inputs, expected, "'");
  }

  @Test
  public void formatVerbs() {
    TurkishMorphology morphology = TurkishMorphology.builder()
        .disableCache()
        .setLexicon("olmak").build();

    WordAnalysisSurfaceFormatter formatter = new WordAnalysisSurfaceFormatter();
    WordAnalysis results = morphology.analyze("olarak");
    Assert.assertTrue(results.analysisCount() > 0);
    for (SingleAnalysis result : results) {
      Assert.assertEquals("olarak", formatter.format(result, null));
      Assert.assertEquals("olarak", formatter.format(result, "'"));
      Assert.assertEquals("Olarak", formatter.formatToCase(result, TITLE_CASE, "'"));
      Assert.assertEquals("OLARAK", formatter.formatToCase(result, UPPER_CASE, "'"));
    }
  }

  @Test
  public void formatNumerals() {
    TurkishMorphology morphology = TurkishMorphology.builder()
        .disableCache()
        .setLexicon(
            "bir [P:Num,Card]",
            "üç [P:Num,Card]",
            "dört [P:Num,Card; A:Voicing]",
            "beş [P:Num,Card]")
        .build();
    String[] inputs = {"1'e", "4'ten", "123'ü", "12,5'ten"};
    String[] expected = {"1'e", "4'ten", "123'ü", "12,5'ten"};

    WordAnalysisSurfaceFormatter formatter = new WordAnalysisSurfaceFormatter();

    for (int i = 0; i < inputs.length; i++) {
      WordAnalysis results = morphology.analyze(inputs[i]);
      int matched = 0;
      for (SingleAnalysis result : results) {
        if (result.getDictionaryItem().primaryPos == PrimaryPos.Numeral) {
          Assert.assertEquals(expected[i], formatter.format(result));
          Assert.assertEquals(expected[i].replace('\'', '’'), formatter.format(result, "’"));
          matched++;
        }
      }
      Assert.assertTrue("Expected Numeral analysis for " + inputs[i], matched > 0);
    }
  }

  @Test
  public void formatAbbreviationAndLocaleEnEnding() {
    TurkishMorphology morphology = TurkishMorphology.builder()
        .disableCache()
        .setLexicon("TBMM [P:Abbrv]", "API [Pr:api; P:Abbrv; A:LocaleEn]")
        .build();
    WordAnalysisSurfaceFormatter formatter = new WordAnalysisSurfaceFormatter();

    SingleAnalysis tbmm = morphology.analyze("TBMM'de").getAnalysisResults().get(0);
    Assert.assertEquals("TBMM'de", formatter.format(tbmm));
    Assert.assertEquals("TBMM’de", formatter.format(tbmm, "’"));

    SingleAnalysis api = morphology.analyze("API'nin").getAnalysisResults().get(0);
    Assert.assertEquals("API'nin", formatter.format(api));
    Assert.assertEquals("API'NİN", formatter.formatToCase(api, UPPER_CASE));
    Assert.assertEquals("api'nin", formatter.formatToCase(api, LOWER_CASE));
  }


  @Test
  public void formatToCase() {
    TurkishMorphology morphology = TurkishMorphology.builder()
        .disableCache()
        .setLexicon("kış", "şiir", "Aydın", "Google [Pr:gugıl]")
        .build();

    String[] inputs =
        {"aydında", "googledan", "Google", "şiirde", "kışçığa", "kış"};

    String[] expectedDefaultCase =
        {"Aydın'da", "Google'dan", "Google", "şiirde", "kışçığa", "kış"};
    String[] expectedLowerCase =
        {"aydın'da", "google'dan", "google", "şiirde", "kışçığa", "kış"};
    String[] expectedUpperCase =
        {"AYDIN'DA", "GOOGLE'DAN", "GOOGLE", "ŞİİRDE", "KIŞÇIĞA", "KIŞ"};
    String[] expectedCapitalCase =
        {"Aydın'da", "Google'dan", "Google", "Şiirde", "Kışçığa", "Kış"};
    String[] expectedUpperRootLowerEndingCase =
        {"AYDIN'da", "GOOGLE'dan", "GOOGLE", "ŞİİRde", "KIŞçığa", "KIŞ"};

    testCaseType(morphology, inputs, expectedDefaultCase,
        DEFAULT_CASE);
    testCaseType(morphology, inputs, expectedLowerCase,
        LOWER_CASE);
    testCaseType(morphology, inputs, expectedUpperCase,
        UPPER_CASE);
    testCaseType(morphology, inputs, expectedCapitalCase,
        TITLE_CASE);
    testCaseType(morphology, inputs, expectedUpperRootLowerEndingCase,
        UPPER_CASE_ROOT_LOWER_CASE_ENDING);
  }

  private void testCaseType(
      TurkishMorphology morphology,
      String[] inputs,
      String[] expected,
      WordAnalysisSurfaceFormatter.CaseType caseType) {

    WordAnalysisSurfaceFormatter formatter = new WordAnalysisSurfaceFormatter();

    int i = 0;
    for (String input : inputs) {
      WordAnalysis results = morphology.analyze(input);
      for (SingleAnalysis result : results) {
        Assert.assertEquals(expected[i], formatter.formatToCase(result, caseType ));
      }
      i++;
    }
  }


  @Test
  public void guessCaseTest() {

    String[] inputs = {"abc", "Abc", "ABC", "Abc'de", "ABC'DE", "ABC.", "ABC'de", "ANKARA’ya",
        "a", "12", "A", "A1"};
    WordAnalysisSurfaceFormatter.CaseType[] expected = {
        LOWER_CASE,
        TITLE_CASE,
        UPPER_CASE,
        TITLE_CASE,
        UPPER_CASE,
        UPPER_CASE,
        UPPER_CASE_ROOT_LOWER_CASE_ENDING,
        UPPER_CASE_ROOT_LOWER_CASE_ENDING,
        LOWER_CASE,
        DEFAULT_CASE,
        UPPER_CASE,
        UPPER_CASE,
    };

    WordAnalysisSurfaceFormatter formatter = new WordAnalysisSurfaceFormatter();

    int i = 0;
    for (String input : inputs) {
      Assert.assertEquals(expected[i], formatter.guessCase(input));
      i++;
    }
  }

  @Test
  public void formatToCaseEdgeCases() {
    TurkishMorphology morphology = TurkishMorphology.builder()
        .disableCache()
        .setLexicon("Ankara")
        .build();
    WordAnalysisSurfaceFormatter formatter = new WordAnalysisSurfaceFormatter();
    SingleAnalysis analysis = morphology.analyze("ankarada").getAnalysisResults().get(0);

    Assert.assertEquals("", formatter.formatToCase(analysis, MIXED_CASE));
    Assert.assertEquals("ANKARA’da",
        formatter.formatToCase(analysis, UPPER_CASE_ROOT_LOWER_CASE_ENDING, "’"));
  }

}
