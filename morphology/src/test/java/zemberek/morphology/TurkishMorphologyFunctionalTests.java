package zemberek.morphology;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Assert;
import org.junit.Test;
import zemberek.core.logging.Log;
import zemberek.core.turkish.SecondaryPos;
import zemberek.morphology.analysis.AnalysisCache;
import zemberek.morphology.analysis.RuleBasedAnalyzer;
import zemberek.morphology.analysis.SingleAnalysis;
import zemberek.morphology.analysis.WordAnalysis;
import zemberek.morphology.lexicon.RootLexicon;
import zemberek.morphology.lexicon.tr.TurkishDictionaryLoader;
import zemberek.morphology.morphotactics.InformalTurkishMorphotactics;
import zemberek.morphology.morphotactics.TurkishMorphotactics;
import zemberek.tokenization.Token;

public class TurkishMorphologyFunctionalTests {

  private TurkishMorphology getEmptyTurkishMorphology() {
    return TurkishMorphology
        .builder()
        .disableCache()
        .build();
  }

  private TurkishMorphology getMorphology(String... lines) {
    return TurkishMorphology
        .builder()
        .setLexicon(lines)
        .disableCache()
        .build();
  }

  private TurkishMorphology getAsciiTolerantMorphology(String... lines) {
    RootLexicon lexicon = TurkishDictionaryLoader.load(lines);
    return TurkishMorphology
        .builder()
        .setLexicon(lines)
        .setLexicon(lexicon)
        .ignoreDiacriticsInAnalysis()
        .disableCache()
        .build();
  }

  @Test
  public void testWordsWithCircumflex() {
    TurkishMorphology morphology = getMorphology("zekâ");
    WordAnalysis result = morphology.analyze("zekâ");
    Assert.assertEquals(1, result.analysisCount());
  }

  @Test
  public void testPossibleProper2() {
    TurkishMorphology morphology = getMorphology("Air");
    Assert.assertEquals(0, morphology.analyze("Air'rrr").analysisCount());
    Assert.assertEquals(1, morphology.analyze("Air").analysisCount());
  }

  @Test
  public void testWordsWithDot() {
    TurkishMorphology morphology = getMorphology("Dr [P:Abbrv]");
    WordAnalysis result = morphology.analyze("Dr.");
    Assert.assertEquals(1, result.analysisCount());
  }

  @Test
  public void testRomanNumeral() {
    TurkishMorphology morphology = getMorphology("dört [P:Num,Card;A:Voicing]");
    WordAnalysis result = morphology.analyze("IV");
    Assert.assertEquals(1, result.analysisCount());
    Assert.assertEquals(
        SecondaryPos.RomanNumeral,
        result.getAnalysisResults().get(0).getDictionaryItem().secondaryPos);
  }

  @Test
  public void testRomanNumeral2() {
    // Instance with no dictionary item.
    TurkishMorphology morphology = getMorphology("dördüncü [P:Num,Ord]");
    WordAnalysis result = morphology.analyze("XXIV.");
    Assert.assertEquals(1, result.analysisCount());
    Assert.assertEquals(
        SecondaryPos.RomanNumeral,
        result.getAnalysisResults().get(0).getDictionaryItem().secondaryPos);
  }

  @Test
  public void testRomanNumeral3() {
    TurkishMorphology morphology = getMorphology("dört [P:Num,Card;A:Voicing]");
    WordAnalysis result = morphology.analyze("XXIV'ten");
    Assert.assertEquals(1, result.analysisCount());
    Assert.assertEquals(
        SecondaryPos.RomanNumeral,
        result.getAnalysisResults().get(0).getDictionaryItem().secondaryPos);
  }

  @Test
  public void testDate() {
    TurkishMorphology morphology = getMorphology("dört [P:Num,Card;A:Voicing]");
    WordAnalysis result = morphology.analyze("1.1.2014");
    Assert.assertEquals(1, result.analysisCount());
    Assert.assertEquals(
        SecondaryPos.Date,
        result.getAnalysisResults().get(0).getDictionaryItem().secondaryPos);
  }

  @Test
  public void testDate2() {
    TurkishMorphology morphology = getMorphology("dört [P:Num,Card;A:Voicing]");
    WordAnalysis result = morphology.analyze("1.1.2014'te");
    Assert.assertEquals(1, result.analysisCount());
    SingleAnalysis analysis = result.getAnalysisResults().get(0);
    Assert.assertEquals(
        SecondaryPos.Date,
        analysis.getDictionaryItem().secondaryPos);
    String lexical = analysis.formatLexical();
    Assert.assertTrue(lexical.endsWith("A3sg+Loc"));
  }

  @Test
  public void testUrl() {
    TurkishMorphology morphology = getMorphology();
    WordAnalysis result = morphology.analyze("www.foo.com");
    Assert.assertEquals(1, result.analysisCount());
    Assert.assertEquals(
        SecondaryPos.Url,
        result.getAnalysisResults().get(0).getDictionaryItem().secondaryPos);
    String lexical = result.getAnalysisResults().get(0).formatLexical();
    Assert.assertTrue(lexical.endsWith("A3sg"));
  }

  @Test
  public void testUrl2() {
    TurkishMorphology morphology = getMorphology();
    WordAnalysis result = morphology.analyze("www.foo.com'da");
    Assert.assertEquals(1, result.analysisCount());
    SingleAnalysis analysis = result.getAnalysisResults().get(0);
    Assert.assertEquals(
        SecondaryPos.Url,
        analysis.getDictionaryItem().secondaryPos);
    String lexical = analysis.formatLexical();
    Assert.assertTrue(lexical.endsWith("A3sg+Loc"));
    Assert.assertEquals("www.foo.com", analysis.getDictionaryItem().lemma);
  }

  @Test
  public void testHashTag() {
    TurkishMorphology morphology = getMorphology();
    WordAnalysis result = morphology.analyze("#haha_ha'ya");
    Assert.assertEquals(1, result.analysisCount());
    SingleAnalysis analysis = result.getAnalysisResults().get(0);
    Assert.assertEquals(
        SecondaryPos.HashTag,
        analysis.getDictionaryItem().secondaryPos);
    String lexical = analysis.formatLexical();
    Assert.assertTrue(lexical.endsWith("A3sg+Dat"));
    Assert.assertEquals("#haha_ha", analysis.getDictionaryItem().lemma);
  }

  @Test
  public void testHashTag2() {
    TurkishMorphology morphology = getMorphology();
    WordAnalysis result = morphology.analyze("#123'efefe");
    Assert.assertEquals(1, result.analysisCount());
    SingleAnalysis analysis = result.getAnalysisResults().get(0);
    Assert.assertEquals(
        SecondaryPos.HashTag,
        analysis.getDictionaryItem().secondaryPos);
    Assert.assertEquals(
        "#123'efefe",
        analysis.getDictionaryItem().lemma);
  }

  @Test
  public void testMention() {
    TurkishMorphology morphology = getMorphology();
    WordAnalysis result = morphology.analyze("@haha_ha'ya");
    Assert.assertEquals(1, result.analysisCount());
    SingleAnalysis analysis = result.getAnalysisResults().get(0);
    Assert.assertEquals(
        SecondaryPos.Mention,
        analysis.getDictionaryItem().secondaryPos);
    String lexical = analysis.formatLexical();
    Assert.assertTrue(lexical.endsWith("A3sg+Dat"));
    Assert.assertEquals("@haha_ha", analysis.getDictionaryItem().lemma);
    Assert.assertTrue(lexical.contains("@haha_ha"));
  }

  @Test
  public void testEmail() {
    TurkishMorphology morphology = getMorphology();
    WordAnalysis result = morphology.analyze("foo@bar.com'a");
    Assert.assertEquals(1, result.analysisCount());
    SingleAnalysis analysis = result.getAnalysisResults().get(0);
    Assert.assertEquals(
        SecondaryPos.Email,
        analysis.getDictionaryItem().secondaryPos);
    String lexical = analysis.formatLexical();
    Assert.assertTrue(lexical.endsWith("A3sg+Dat"));
    Assert.assertEquals("foo@bar.com", analysis.getDictionaryItem().lemma);
  }

  @Test
  public void testTime() {
    TurkishMorphology morphology = getMorphology("otuz [P:Num,Card]");
    WordAnalysis result = morphology.analyze("20:30'da");
    Assert.assertEquals(1, result.analysisCount());
    Assert.assertEquals(
        SecondaryPos.Clock,
        result.getAnalysisResults().get(0).getDictionaryItem().secondaryPos);
  }


  @Test
  public void testTime2() {
    TurkishMorphology morphology = getMorphology("dört [P:Num,Card;A:Voicing]");
    WordAnalysis result = morphology.analyze("10:24'te");
    Assert.assertEquals(1, result.analysisCount());
    SingleAnalysis analysis = result.getAnalysisResults().get(0);
    Assert.assertEquals(
        SecondaryPos.Clock,
        analysis.getDictionaryItem().secondaryPos);
    String lexical = analysis.formatLexical();
    Assert.assertTrue(lexical.endsWith("A3sg+Loc"));
  }

  @Test
  public void testRatio() {
    TurkishMorphology morphology = getMorphology("iki [P:Num,Card]");
    WordAnalysis result = morphology.analyze("1/2");
    Assert.assertEquals(1, result.analysisCount());
    Assert.assertEquals(
        SecondaryPos.Ratio,
        result.getAnalysisResults().get(0).getDictionaryItem().secondaryPos);
  }

  @Test
  public void testPercent() {
    TurkishMorphology morphology = getMorphology("iki [P:Num,Card]");
    String[] correct = {"%2", "%2'si", "%2.2'si", "%2,2'si"};
    for (String s : correct) {
      WordAnalysis result = morphology.analyze(s);
      Assert.assertEquals("Failed for " + s, 1, result.analysisCount());
      Assert.assertEquals("Failed for " + s,
          SecondaryPos.Percentage,
          result.getAnalysisResults().get(0).getDictionaryItem().secondaryPos);
    }
  }


  @Test
  public void testEmoticon() {
    TurkishMorphology morphology = getEmptyTurkishMorphology();
    WordAnalysis result = morphology.analyze(":)");
    Assert.assertEquals(1, result.analysisCount());
    Assert.assertEquals(
        SecondaryPos.Emoticon,
        result.getAnalysisResults().get(0).getDictionaryItem().secondaryPos);
  }

  @Test
  public void testEmoji() {
    TurkishMorphology morphology = getMorphology("güzel [P:Adj]");
    for (String emoji : new String[]{"🥰", "❤", "🇹🇷", "👨‍👩‍👧‍👦"}) {
      WordAnalysis result = morphology.analyze(emoji);
      Assert.assertEquals(1, result.analysisCount());
      Assert.assertEquals(
          SecondaryPos.Emoticon,
          result.getAnalysisResults().get(0).getDictionaryItem().secondaryPos);
    }
    var sentence = morphology.analyzeAndDisambiguate("güzel 🥰");
    Assert.assertEquals(2, sentence.size());
    Assert.assertEquals(
        SecondaryPos.Emoticon,
        sentence.bestAnalysis().get(1).getDictionaryItem().secondaryPos);
  }

  @Test
  public void testForeingLocale() {
    TurkishMorphology morphology = getMorphology("UNICEF [A:LocaleEn]");

    WordAnalysis result = morphology.analyze("Unicefte");
    Assert.assertEquals(1, result.analysisCount());

    morphology = getMorphology("UNICEF");
    result = morphology.analyze("Unicefte");
    Assert.assertEquals(0, result.analysisCount());
  }

  @Test
  public void testWordsWithDash() {
    // Instance with no dictionary item.
    TurkishMorphology morphology = getEmptyTurkishMorphology();
    WordAnalysis result = morphology.analyze("Blah-Foo'ya");
    Assert.assertEquals(1, result.analysisCount());
    Assert.assertEquals("Blah-foo", result.getAnalysisResults().get(0).getDictionaryItem().lemma);
  }

  @Test
  public void testSingleQuotePunctuation() {
    TurkishMorphology morphology = getMorphology("' [P:Punc]");
    WordAnalysis result = morphology.analyze("'");
    Assert.assertEquals(1, result.analysisCount());
    Assert.assertEquals("'", result.getAnalysisResults().get(0).getDictionaryItem().lemma);
  }

  @Test
  public void testAnalyzeSentenceWithDisabledCache() {
    TurkishMorphology morphology = getMorphology("elma", "' [P:Punc]");
    List<WordAnalysis> analyses = morphology.analyzeSentence("elma '");
    Assert.assertEquals(2, analyses.size());
    Assert.assertEquals(1, analyses.get(0).analysisCount());
    Assert.assertEquals(1, analyses.get(1).analysisCount());
  }

  @Test
  public void testMultiApostropheWords() {
    TurkishMorphology morphology = getMorphology("Kur'an [P:Prop]");
    WordAnalysis result = morphology.analyze("Kur'an'da");
    Assert.assertEquals(1, result.analysisCount());

    TurkishMorphology emptyMorphology = getEmptyTurkishMorphology();
    WordAnalysis oovResult = emptyMorphology.analyze("Eto'o'nun");
    Assert.assertEquals(2, oovResult.analysisCount());
    Assert.assertEquals("Eto'o", oovResult.getAnalysisResults().get(0).getDictionaryItem().lemma);
  }

  @Test
  public void testInternalOttomanApostropheFallback() {
    TurkishMorphology morphology = TurkishMorphology.createWithDefaults();
    Assert.assertTrue(
        morphology.analyze("san'at").stream()
            .anyMatch(a -> a.getDictionaryItem().lemma.equals("sanat")));
    Assert.assertTrue(
        morphology.analyze("san'atı").stream()
            .anyMatch(a -> a.getDictionaryItem().lemma.equals("sanat")));
    Assert.assertTrue(
        morphology.analyze("te'lif").stream()
            .anyMatch(a -> a.getDictionaryItem().lemma.equals("telif")));
    Assert.assertTrue(
        morphology.analyze("i'lan").stream()
            .anyMatch(a -> a.getDictionaryItem().lemma.equals("ilân")));
    Assert.assertTrue(
        morphology.analyze("Kur'an").stream()
            .anyMatch(a -> a.getDictionaryItem().lemma.equals("Kuran")));

    for (String foreign : new String[]{"Matt'in", "Levi's", "McDonald's", "Erdoğan'n"}) {
      Assert.assertEquals("Expected no parse for " + foreign, 0, morphology.analyze(foreign).analysisCount());
    }
  }

  @Test
  public void testAbbreviationWithAndWithoutDerivations() {
    TurkishMorphology morphology = getMorphology(
        "ABD [P:Abbrv; Pr:abede]",
        "TL [P:Abbrv; Pr:tele]",
        "km [P:Abbrv; Pr:keme]",
        "CEO [P:Abbrv; Pr:siyo]",
        "GSYH [P:Abbrv; Pr:geseyehe]");
    Assert.assertEquals(1, morphology.analyze("ABD'li").analysisCount());
    Assert.assertEquals(1, morphology.analyze("ABD'siz").analysisCount());
    Assert.assertTrue(morphology.analyze("TL'lik").stream().anyMatch(a -> !a.isRuntime()));
    Assert.assertTrue(morphology.analyze("km'lik").stream().anyMatch(a -> !a.isRuntime()));
    Assert.assertTrue(morphology.analyze("CEO'su").stream().anyMatch(a -> !a.isRuntime()));
    Assert.assertTrue(morphology.analyze("CEO'sunun").stream().anyMatch(a -> !a.isRuntime()));
    Assert.assertTrue(morphology.analyze("CEO'ları").stream().anyMatch(a -> !a.isRuntime()));
    Assert.assertTrue(morphology.analyze("GSYH'si").stream().anyMatch(a -> !a.isRuntime()));
    Assert.assertTrue(morphology.analyze("CEO'm").stream().noneMatch(a -> !a.isRuntime()));
  }

  @Test
  public void testAlphanumericAndCountryCodeUrlTokens() {
    TurkishMorphology morphology = getEmptyTurkishMorphology();
    Assert.assertEquals(2, morphology.analyze("S3'ün").analysisCount());
    Assert.assertEquals(2, morphology.analyze("A3'ün").analysisCount());
    Assert.assertEquals(1, morphology.analyze("3G'ye").analysisCount());
    Assert.assertEquals(1, morphology.analyze("meb.gov.tr'den").analysisCount());
  }

  @Test
  public void testAnalysisCache() {
    AnalysisCache cache = AnalysisCache.builder().dynamicCacheSize(16, 128).build();
    AtomicInteger stringCalls = new AtomicInteger();
    AtomicInteger tokenCalls = new AtomicInteger();

    cache.getAnalysis("elma", k -> {
      stringCalls.incrementAndGet();
      return WordAnalysis.EMPTY_INPUT_RESULT;
    });
    cache.getAnalysis("elma", k -> {
      stringCalls.incrementAndGet();
      return WordAnalysis.EMPTY_INPUT_RESULT;
    });
    Assert.assertEquals(1, stringCalls.get());

    Token token = new Token("armut", Token.Type.Word, 0, 4);
    cache.getAnalysis(token, t -> {
      tokenCalls.incrementAndGet();
      return WordAnalysis.EMPTY_INPUT_RESULT;
    });
    cache.getAnalysis(token, t -> {
      tokenCalls.incrementAndGet();
      return WordAnalysis.EMPTY_INPUT_RESULT;
    });
    Assert.assertEquals(1, tokenCalls.get());
    Assert.assertTrue(cache.toString().contains("Hit rate:"));

    cache.invalidateDynamicCache();
    cache.getAnalysis("elma", k -> {
      stringCalls.incrementAndGet();
      return WordAnalysis.EMPTY_INPUT_RESULT;
    });
    Assert.assertEquals(2, stringCalls.get());

    Token sameTextWord = new Token("I", Token.Type.Word, 0, 0);
    Token sameTextRoman = new Token("I", Token.Type.RomanNumeral, 0, 0);
    WordAnalysis wordResult = new WordAnalysis("I", "i", java.util.List.of());
    WordAnalysis romanResult = new WordAnalysis("I", "I", java.util.List.of());
    WordAnalysis stringResult = new WordAnalysis("I", "str", java.util.List.of());
    AtomicInteger distinctTypeCalls = new AtomicInteger();

    Assert.assertSame(stringResult, cache.getAnalysis("I", k -> {
      distinctTypeCalls.incrementAndGet();
      return stringResult;
    }));
    Assert.assertSame(wordResult, cache.getAnalysis(sameTextWord, t -> {
      distinctTypeCalls.incrementAndGet();
      return wordResult;
    }));
    Assert.assertSame(romanResult, cache.getAnalysis(sameTextRoman, t -> {
      distinctTypeCalls.incrementAndGet();
      return romanResult;
    }));
    Assert.assertSame(wordResult, cache.getAnalysis(sameTextWord, t -> {
      distinctTypeCalls.incrementAndGet();
      return romanResult;
    }));
    Assert.assertSame(romanResult, cache.getAnalysis(sameTextRoman, t -> {
      distinctTypeCalls.incrementAndGet();
      return wordResult;
    }));
    Assert.assertEquals(3, distinctTypeCalls.get());

    AnalysisCache disabled = AnalysisCache.builder().disableDynamicCache().build();
    Assert.assertEquals("Cache is disabled.", disabled.toString());
  }

  @Test
  public void testUnidentifiedWordNoVowel() {
    TurkishMorphology morphology = getMorphology();
    WordAnalysis result = morphology.analyze("gnctrkcll");
    Assert.assertEquals(0, result.analysisCount());
  }

  @Test
  public void testAbbreviationVoicing_Issue_183() {
    TurkishMorphology morphology = getMorphology("Tübitak [P:Abbrv]");
    WordAnalysis result = morphology.analyze("Tübitak'a");
    Assert.assertEquals(1, result.analysisCount());
    result = morphology.analyze("Tübitaka");
    Assert.assertEquals(1, result.analysisCount());
    result = morphology.analyze("Tübitağa");
    Assert.assertEquals(0, result.analysisCount());
  }

  @Test
  public void testAbbreviationShouldNotGetBecomeOrAcquire_Issue218() {
    TurkishMorphology morphology = getMorphology("aa [P:Abbrv]");
    WordAnalysis result = morphology.analyze("aalaş");
    Assert.assertEquals(0, result.analysisCount());
    result = morphology.analyze("aalan");
    Assert.assertEquals(0, result.analysisCount());
  }

  @Test
  public void testAsciiTolerantMorphology() {
    // Instance with no dictionary item.
    TurkishMorphology morphology = getAsciiTolerantMorphology(
        "sıra", "şıra", "armut", "kazan", "ekonomik [P:Adj]", "insan");
    RuleBasedAnalyzer analyzer = morphology.getAnalyzer();
    List<SingleAnalysis> result;
    result = analyzer.analyze("ekonomık");
    Assert.assertTrue(containsAllDictionaryLemma(result, "ekonomik"));
    result = analyzer.analyze("sira");
    Assert.assertEquals(2, result.size());
    Assert.assertTrue(containsAllDictionaryLemma(result, "sıra", "şıra"));
    result = analyzer.analyze("siraci");
    Assert.assertTrue(containsAllDictionaryLemma(result, "sıra", "şıra"));
    result = analyzer.analyze("armutcuga");
    Assert.assertTrue(containsAllDictionaryLemma(result, "armut"));
    result = analyzer.analyze("kazancıga");
    Assert.assertTrue(containsAllDictionaryLemma(result, "kazan"));
    result = analyzer.analyze("kazanciga");
    Assert.assertTrue(containsAllDictionaryLemma(result, "kazan"));
    result = analyzer.analyze("kazançiğimizdan");
    Assert.assertTrue(containsAllDictionaryLemma(result, "kazan"));
    result = analyzer.analyze("ınsanların");
    Assert.assertTrue(containsAllDictionaryLemma(result, "insan"));

    TurkishMorphology propTolerant = getAsciiTolerantMorphology("Türkiye", "İstanbul");
    Assert.assertTrue(propTolerant.analyze("Turkiye'ye").stream()
        .anyMatch(a -> !a.isRuntime() && a.getDictionaryItem().lemma.equals("Türkiye")));
    Assert.assertTrue(propTolerant.analyze("Istanbul'da").stream()
        .anyMatch(a -> !a.isRuntime() && a.getDictionaryItem().lemma.equals("İstanbul")));
    Assert.assertTrue(propTolerant.analyze("Turkiye'den").stream()
        .anyMatch(a -> !a.isRuntime() && a.getDictionaryItem().lemma.equals("Türkiye")));

    TurkishMorphology propStrict = getMorphology("Türkiye");
    Assert.assertTrue(propStrict.analyze("Turkiye'ye").stream()
        .noneMatch(a -> !a.isRuntime() && a.getDictionaryItem().lemma.equals("Türkiye")));
  }

  @Test
  public void testLexiconEngineAndPhoneticFixes() throws Exception {
    TurkishMorphology morphology = getMorphology(
        "API [Pr:api; P:Abbrv; A:LocaleEn]",
        "FBI [Pr:efbiay; P:Abbrv; A:LocaleEn]",
        "UNICEF [A:LocaleEn]",
        "LinkedIn [Pr:linktin; A:LocaleEn]",
        "IDEAL [A:LocaleEn, InverseHarmony]",
        "TOGG [Pr:tog; P:Abbrv]",
        "Netflix",
        "e-posta",
        "Hint-Avrupa",
        "Alm. [Pr:almanca; P:Abbrv]",
        "alver",
        "sıfır [P:Num]",
        "dört [P:Num; A:Voicing]",
        "beş [P:Num]",
        "yirmi [P:Num]",
        "trilyon [P:Num,Card]",
        "milyonuncu [P:Num,Ord]"
    );

    // 1. LocaleEn uppercase 'I', lowercase 'i', mixed/ALL-CAPS Turkish apostrophe suffixes
    for (String form : new String[]{
        "API", "api", "API'ye", "api'ye", "API'NİN",
        "FBI", "FBI'ın", "FBI'IN", "FBI'DAN",
        "UNICEF", "UNICEF'te", "UNICEF'İN", "UNICEF’İN", "Unicefte",
        "LinkedIn", "LinkedIn'de", "LINKEDIN'DE", "linkedin'de",
        "IDEAL", "IDEAL'de", "IDEAL'İN", "ideal'de"
    }) {
      Assert.assertTrue(
          "Expected lexical analysis for " + form,
          morphology.analyze(form).stream().anyMatch(a -> !a.isRuntime()));
    }
    Assert.assertTrue(morphology.analyze("API'ya").stream().noneMatch(a -> !a.isRuntime()));
    Assert.assertTrue(morphology.analyze("FBI'in").stream().noneMatch(a -> !a.isRuntime()));

    // 2. -og abbreviation must not voice to *toğ
    Assert.assertTrue(morphology.analyze("TOGG'un").analysisCount() > 0);
    Assert.assertTrue(morphology.analyze("TOGG'a").analysisCount() > 0);

    // 3. -x -> -ks voiceless suffix harmony (both known dictionary item and unknown proper noun)
    Assert.assertTrue(morphology.analyze("Netflix'te").analysisCount() > 0);
    Assert.assertTrue(morphology.analyze("Netflix'ten").analysisCount() > 0);
    Assert.assertTrue(morphology.analyze("SpaceX'te").analysisCount() > 0);

    // 4. Hyphenated and dotted lemmas preserve '-' in stem & generation without merging unhyphenated lemmas
    Assert.assertTrue(morphology.analyze("e-posta").analysisCount() > 0);
    Assert.assertEquals("e-posta", morphology.analyze("e-postaya").getAnalysisResults().get(0).getStem());
    Assert.assertEquals(
        java.util.List.of("e-postaya"),
        morphology.getWordGenerator()
            .generate(morphology.getLexicon().getItemById("e-posta_Noun"), "A3sg", "Pnon", "Dat")
            .stream().map(r -> r.surface).toList());
    Assert.assertTrue(morphology.analyze("Hint-Avrupa").analysisCount() > 0);
    Assert.assertTrue(morphology.analyze("Alm.").analysisCount() > 0);
    Assert.assertEquals(0, morphology.analyze("al-ver").analysisCount());

    // 5. .00 / :00 clock times follow hour harmony (TDK rule: 20.00'de, 15.00'te, 04.00'e, 00.00'da, 00:00'da)
    Assert.assertTrue(morphology.analyze("20.00'de").analysisCount() > 0);
    Assert.assertTrue(morphology.analyze("15.00'te").analysisCount() > 0);
    Assert.assertTrue(morphology.analyze("04.00'e").analysisCount() > 0);
    Assert.assertTrue(
        morphology.analyze("00:00'da").getAnalysisResults().stream()
            .anyMatch(a -> a.getDictionaryItem().secondaryPos == SecondaryPos.Clock));
    Assert.assertTrue(
        morphology.analyze("00.00'da").getAnalysisResults().stream()
            .anyMatch(a -> a.getDictionaryItem().secondaryPos == SecondaryPos.Clock));
    Assert.assertTrue(
        morphology.analyze("1000000000000'dan").getAnalysisResults().stream()
            .anyMatch(a -> a.getDictionaryItem().secondaryPos == SecondaryPos.Cardinal));
    Assert.assertTrue(
        morphology.analyze("1000000.").getAnalysisResults().stream()
            .anyMatch(a -> a.getDictionaryItem().secondaryPos == SecondaryPos.Ordinal));
  }

  private boolean containsAllDictionaryLemma(List<SingleAnalysis> analyses, String... item) {

    for (String i : item) {
      boolean fail = true;
      for (SingleAnalysis s : analyses) {
        if (s.getDictionaryItem().lemma.contains(i)) {
          fail = false;
          break;
        }
      }
      if (fail) {
        Log.info("Failed to find item %s", i);
        return false;
      }
    }
    return true;
  }


  @Test
  public void alternativePronunciationsSingleItemTest() throws Exception {
    TurkishMorphology morph = TurkishMorphology.builder()
        .setLexicon(
            "Btk [Pr:beteka,beteke; P:Abbrv]",
            "CIA [Pr:siayey,sia,siaye; P:Abbrv; A:LocaleEn]",
            "Arsenal [Pr:arsenel,arsenal]")
        .disableUnidentifiedTokenAnalyzer()
        .build();

    Assert.assertEquals(3, morph.getLexicon().size());

    // Bare forms must produce strictly 1 analysis (CannotTerminate blocks secondary transitions)
    Assert.assertEquals(1, morph.analyze("BTK").analysisCount());
    Assert.assertEquals(1, morph.analyze("CIA").analysisCount());
    Assert.assertEquals(1, morph.analyze("cia").analysisCount());
    Assert.assertEquals(1, morph.analyze("Arsenal").analysisCount());

    // Both suffix harmonies parse as the exact same single DictionaryItem
    Assert.assertEquals(1, morph.analyze("BTK'nın").analysisCount());
    Assert.assertEquals(1, morph.analyze("BTK'nin").analysisCount());
    Assert.assertEquals(
        morph.analyze("BTK'nın").getAnalysisResults().get(0).getDictionaryItem(),
        morph.analyze("BTK'nin").getAnalysisResults().get(0).getDictionaryItem());

    // LocaleEn + multiple pronunciations (including overlapping locative -de deduplication)
    Assert.assertEquals(1, morph.analyze("CIA'in").analysisCount());
    Assert.assertEquals(1, morph.analyze("CIA'nın").analysisCount());
    Assert.assertEquals(1, morph.analyze("CIA'nin").analysisCount());
    Assert.assertEquals(1, morph.analyze("CIA'de").analysisCount());
    Assert.assertEquals(1, morph.analyze("CIA'da").analysisCount());
    Assert.assertEquals(1, morph.analyze("Arsenal'de").analysisCount());
    Assert.assertEquals(1, morph.analyze("Arsenal'da").analysisCount());
    Assert.assertEquals(
        java.util.List.of("beteke"),
        morph.getLexicon().getItemById("Btk_Noun_Abbrv").alternativePronunciations);
  }

  @Test
  public void useDefaultLexiconTest() {
    TurkishMorphology morph = TurkishMorphology.builder()
        .useDefaultLexicon()
        .useInformalAnalysis()
        .disableCache()
        .build();

    Assert.assertSame(RootLexicon.getDefault(), morph.getLexicon());
    Assert.assertTrue(morph.analyze("kitaplar").isCorrect());
    Assert.assertTrue(morph.analyze("gidiyo").isCorrect());
  }

  @Test
  public void setMorphotacticsSharesGraphAndGuardsTest() throws Exception {
    RootLexicon lexicon = TurkishDictionaryLoader.load("sıra", "şıra", "yapmak");
    InformalTurkishMorphotactics shared = new InformalTurkishMorphotactics(lexicon);
    TurkishMorphology exact = TurkishMorphology.builder()
        .setLexicon("kitap").setMorphotactics(shared).useInformalAnalysis()
        .disableUnidentifiedTokenAnalyzer().disableCache().build();
    TurkishMorphology ascii = TurkishMorphology.builder()
        .setMorphotactics(shared).ignoreDiacriticsInAnalysis()
        .disableUnidentifiedTokenAnalyzer().disableCache().build();

    Assert.assertSame(shared, exact.getMorphotactics());
    Assert.assertSame(shared, ascii.getMorphotactics());
    Assert.assertSame(shared.getStemTransitions(), exact.getAnalyzer().getStemTransitions());
    Assert.assertSame(shared.getStemTransitions(), ascii.getAnalyzer().getStemTransitions());
    Assert.assertSame(lexicon, exact.getLexicon());
    Assert.assertSame(lexicon, ascii.getLexicon());
    Assert.assertFalse(exact.analyze("yapicam").isCorrect());
    Assert.assertTrue(TurkishMorphology.builder().setLexicon("kitap").setMorphotactics(null)
        .disableCache().build().analyze("kitaplar").isCorrect());
    Assert.assertThrows(IllegalArgumentException.class, () -> TurkishMorphology.builder()
        .setMorphotactics(new TurkishMorphotactics(lexicon)).useInformalAnalysis().build());
    Assert.assertThrows(NullPointerException.class, () -> TurkishMorphology.builder()
        .setMorphotactics(new TurkishMorphotactics() {}).build());

    CountDownLatch start = new CountDownLatch(1);
    try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
      Future<?>[] futures = new Future<?>[8];
      for (int t = 0; t < futures.length; t++) {
        boolean useAscii = (t % 2 == 0);
        futures[t] = pool.submit(() -> {
          start.await();
          for (int i = 0; i < 200; i++) {
            TurkishMorphology m = useAscii ? ascii : exact;
            Assert.assertEquals(useAscii ? 2 : 0, m.analyze("sira").analysisCount());
            Assert.assertTrue(m.analyze(useAscii ? "yapicam" : "yapıcam").isCorrect());
            Assert.assertEquals(0, m.analyze("Xyzqwert'in").analysisCount());
            Assert.assertEquals(0, m.analyze("#test123").analysisCount());
          }
          return null;
        });
      }
      start.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    }
  }
}
