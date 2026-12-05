package zemberek.normalization;

import com.google.common.collect.Lists;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.Assert;
import org.junit.Ignore;
import org.junit.Test;
import zemberek.core.ScoredItem;
import zemberek.core.collections.FloatValueMap;
import zemberek.morphology.TurkishMorphology;

public class CharacterGraphDecoderTest {

  @Test
  public void transpositionTest() {
    CharacterGraphDecoder spellChecker = new CharacterGraphDecoder(1);
    String vocabulary = "elma";
    spellChecker.addWord(vocabulary);
    List<String> suggestions = spellChecker.getSuggestions("emla");
    Assert.assertEquals(1, suggestions.size());
    Assert.assertEquals("elma", suggestions.get(0));
  }

  @Test
  public void simpleDecodeTest() {
    CharacterGraphDecoder spellChecker = new CharacterGraphDecoder(1);
    String vocabulary = "elma";
    spellChecker.addWord(vocabulary);
    Assert.assertTrue(spellChecker.decode(vocabulary).contains(vocabulary));
    check1Distance(spellChecker, "elma");
    spellChecker.addWord("armut");
    spellChecker.addWord("ayva");
    check1Distance(spellChecker, "armut");
  }

  @Test
  public void simpleDecodeTest2() {
    CharacterGraphDecoder spellChecker = new CharacterGraphDecoder(1);
    spellChecker.addWords("apple", "apples");
    FloatValueMap<String> res = spellChecker.decode("apple");
    for (String re : res) {
      System.out.println(re);
    }
  }

  @Test
  public void simpleDecodeTest3() {
    CharacterGraphDecoder spellChecker = new CharacterGraphDecoder(1);
    spellChecker.addWords("apple", "apples");
    List<ScoredItem<String>> res = spellChecker.getSuggestionsWithScores("apple");
    for (ScoredItem<String> re : res) {
      System.out.println(re.item);
    }
  }

  @Test
  public void sortedResultSet() {
    CharacterGraphDecoder spellChecker = new CharacterGraphDecoder(1);
    spellChecker.addWords("apple", "apples", "app", "foo");
    List<String> res = spellChecker.getSuggestionsSorted("apple");
    Assert.assertEquals(2, res.size());
    Assert.assertEquals("apple", res.get(0));
    Assert.assertEquals("apples", res.get(1));
  }

  @Test
  public void asciiTolerantTest() {
    CharacterGraphDecoder spellChecker = new CharacterGraphDecoder(1);
    spellChecker.addWords("şıra", "sıra", "kömür", "giriş");
    CharacterGraphDecoder.CharMatcher matcher = CharacterGraphDecoder.DIACRITICS_IGNORING_MATCHER;
    List<ScoredItem<String>> res = spellChecker.getSuggestionsWithScores("komur", matcher);
    Assert.assertEquals(1, res.size());
    Assert.assertEquals("kömür", res.get(0).item);

    res = spellChecker.getSuggestionsWithScores("sıra", matcher);
    Assert.assertEquals(2, res.size());
    assertContainsAll(res, "sıra", "şıra");

    res = spellChecker.getSuggestionsWithScores("gırıs", matcher);
    Assert.assertEquals(1, res.size());
    assertContainsAll(res, "giriş");
  }


  @Test
  public void multiWordDecodeTest() {

    CharacterGraphDecoder spellChecker = new CharacterGraphDecoder(1);
    spellChecker.addWords("çak", "sak", "saka", "bak", "çaka", "çakal", "sakal");

    FloatValueMap<String> result = spellChecker.decode("çak");

    Assert.assertEquals(4, result.size());
    assertContainsAll(result, "çak", "sak", "bak", "çaka");

    double delta = 0.0001;
    Assert.assertEquals(0, result.get("çak"), delta);
    Assert.assertEquals(1, result.get("sak"), delta);
    Assert.assertEquals(1, result.get("bak"), delta);
    Assert.assertEquals(1, result.get("çaka"), delta);

    result = spellChecker.decode("çaka");

    Assert.assertEquals(4, result.size());
    assertContainsAll(result, "çaka", "saka", "çakal", "çak");

    Assert.assertEquals(0, result.get("çaka"), delta);
    Assert.assertEquals(1, result.get("saka"), delta);
    Assert.assertEquals(1, result.get("çakal"), delta);
    Assert.assertEquals(1, result.get("çak"), delta);
  }

  @Test
  @Ignore("Not a unit test.")
  public void performanceTest() throws Exception {
    Path r = Paths.get(ClassLoader.getSystemResource("zemberek-parsed-words-min30.txt").toURI());
    List<String> words = Files.readAllLines(r, StandardCharsets.UTF_8);
    CharacterGraphDecoder spellChecker = new CharacterGraphDecoder(1);
    spellChecker.addWords(words);
    long start = System.currentTimeMillis();
    int solutionCount = 0;
    int c = 0;
    for (String word : words) {
      List<String> result = spellChecker.getSuggestionsSorted(word);
      solutionCount += result.size();
      if (c++ > 20000) {
        break;
      }
    }
    System.out.println("Elapsed: " + (System.currentTimeMillis() - start));
    System.out.println("Solution count:" + solutionCount);
  }

  private void assertContainsAll(FloatValueMap<String> set, String... words) {
    for (String word : words) {
      Assert.assertTrue(set.contains(word));
    }
  }

  private void assertContainsAll(List<ScoredItem<String>> list, String... words) {
    Set<String> set = list.stream().map(s1 -> s1.item).collect(Collectors.toSet());
    for (String word : words) {
      Assert.assertTrue(set.contains(word));
    }
  }

  private void check1Distance(CharacterGraphDecoder spellChecker, String expected) {
    Set<String> randomDeleted = randomDelete(expected, 1);
    for (String s : randomDeleted) {
      FloatValueMap<String> res = spellChecker.decode(s);
      Assert.assertEquals(s, 1, res.size());
      Assert.assertTrue(s, res.contains(expected));
    }

    Set<String> randomInserted = randomInsert(expected, 1);
    for (String s : randomInserted) {
      FloatValueMap<String> res = spellChecker.decode(s);
      Assert.assertEquals(s, 1, res.size());
      Assert.assertTrue(s, res.contains(expected));
    }

    Set<String> randomSubstitute = randomSubstitute(expected, 1);
    for (String s : randomSubstitute) {
      FloatValueMap<String> res = spellChecker.decode(s);
      Assert.assertEquals(s, 1, res.size());
      Assert.assertTrue(s, res.contains(expected));
    }

    Set<String> transpositions = transpositions(expected);
    for (String s : transpositions) {
      FloatValueMap<String> res = spellChecker.decode(s);
      Assert.assertEquals(s, 1, res.size());
      Assert.assertTrue(s, res.contains(expected));
    }
  }

  @Test
  public void nearKeyCheck() {
    CharacterGraphDecoder spellChecker = new CharacterGraphDecoder(
        1,
        CharacterGraphDecoder.TURKISH_Q_NEAR_KEY_MAP);
    String vocabulary = "elma";
    spellChecker.addWord(vocabulary);
    Assert.assertTrue(spellChecker.decode(vocabulary).contains(vocabulary));

    // "r" is near key "e" therefore it give a smaller penalty.
    FloatValueMap<String> res1 = spellChecker.decode("rlma");
    Assert.assertTrue(res1.contains("elma"));
    FloatValueMap<String> res2 = spellChecker.decode("ylma");
    Assert.assertTrue(res2.contains("elma"));
    Assert.assertTrue(res1.get("elma") < res2.get("elma"));
  }

  @Test
  public void nearKeyCheckTurkishNonAscii() {
    CharacterGraphDecoder spellChecker = new CharacterGraphDecoder(
        1,
        CharacterGraphDecoder.TURKISH_Q_NEAR_KEY_MAP);
    spellChecker.addWords("çay", "dağ", "kuş");

    // 'ö' is near 'ç' on Turkish Q keyboard (0.5 penalty vs 1.0 for distant 'k').
    FloatValueMap<String> nearC = spellChecker.decode("öay");
    FloatValueMap<String> farC = spellChecker.decode("kay");
    Assert.assertEquals(0.5f, nearC.get("çay"), 0.0001f);
    Assert.assertEquals(1.0f, farC.get("çay"), 0.0001f);

    // 'ü' is near 'ğ', and 'l' is near 'ş'.
    Assert.assertEquals(0.5f, spellChecker.decode("daü").get("dağ"), 0.0001f);
    Assert.assertEquals(0.5f, spellChecker.decode("kul").get("kuş"), 0.0001f);
  }

  Set<String> randomDelete(String input, int d) {
    Set<String> result = new HashSet<>();
    Random r = new Random(0xbeef);
    for (int i = 0; i < 100; i++) {
      StringBuilder sb = new StringBuilder(input);
      for (int j = 0; j < d; j++) {
        sb.deleteCharAt(r.nextInt(sb.length()));
      }
      result.add(sb.toString());
    }
    return result;
  }

  Set<String> randomInsert(String input, int d) {
    Set<String> result = new HashSet<>();
    Random r = new Random(0xbeef);
    for (int i = 0; i < 100; i++) {
      StringBuilder sb = new StringBuilder(input);
      for (int j = 0; j < d; j++) {
        sb.insert(r.nextInt(sb.length() + 1), "x");
      }
      result.add(sb.toString());
    }
    return result;
  }

  Set<String> randomSubstitute(String input, int d) {
    Set<String> result = new HashSet<>();
    Random r = new Random(0xbeef);
    for (int i = 0; i < 100; i++) {
      StringBuilder sb = new StringBuilder(input);
      for (int j = 0; j < d; j++) {
        int start = r.nextInt(sb.length());
        sb.replace(start, start + 1, "x");
      }
      result.add(sb.toString());
    }
    return result;
  }

  Set<String> transpositions(String input) {
    Set<String> result = new HashSet<>();
    for (int i = 0; i < input.length() - 1; i++) {
      StringBuilder sb = new StringBuilder(input);
      char tmp = sb.charAt(i);
      sb.setCharAt(i, sb.charAt(i + 1));
      sb.setCharAt(i + 1, tmp);
      result.add(sb.toString());
    }
    return result;
  }

  @Test
  public void stemEndingTest1() {
    TurkishMorphology morphology = TurkishMorphology.builder()
        .setLexicon("bakmak", "gelmek").build();
    List<String> endings = Lists.newArrayList("acak", "ecek");
    StemEndingGraph graph = new StemEndingGraph(morphology, endings);
    CharacterGraphDecoder spellChecker = new CharacterGraphDecoder(graph.stemGraph);
    List<String> res = spellChecker.getSuggestions("bakcaak");
    Assert.assertEquals(1, res.size());
    Assert.assertEquals("bakacak", res.get(0));
  }

  @Test
  public void stemEndingTest2() {
    TurkishMorphology morphology = TurkishMorphology.builder()
        .setLexicon("üzmek", "yüz", "güz").build();
    List<String> endings = Lists.newArrayList("düm");
    StemEndingGraph graph = new StemEndingGraph(morphology, endings);
    CharacterGraphDecoder spellChecker = new CharacterGraphDecoder(graph.stemGraph);
    List<ScoredItem<String>> res = spellChecker.getSuggestionsWithScores("yüzdüm");
    Assert.assertEquals(3, res.size());
    assertContainsAll(res, "yüzdüm", "üzdüm", "güzdüm");
  }

  @Test
  public void stemEndingTest3() {
    TurkishMorphology morphology = TurkishMorphology.builder().setLexicon("o", "ol", "ola")
        .build();
    List<String> endings = Lists.newArrayList("arak", "acak");
    StemEndingGraph graph = new StemEndingGraph(morphology, endings);
    CharacterGraphDecoder spellChecker = new CharacterGraphDecoder(graph.stemGraph);
    List<ScoredItem<String>> res = spellChecker.getSuggestionsWithScores("olarak");
    assertContainsAll(res, "olarak", "olacak", "olaarak");
  }

  @Test
  public void stemEndingTest() {
    TurkishMorphology morphology = TurkishMorphology.builder()
        .setLexicon("Türkiye", "Bayram").build();
    List<String> endings = Lists.newArrayList("ında", "de");
    StemEndingGraph graph = new StemEndingGraph(morphology, endings);
    CharacterGraphDecoder spellChecker = new CharacterGraphDecoder(graph.stemGraph);
    List<ScoredItem<String>> res = spellChecker.getSuggestionsWithScores("türkiyede");
    assertContainsAll(res, "türkiyede");
  }

  @Test
  public void diacriticsIgnoringMatcherMappingsTest() {
    CharacterGraphDecoder.CharMatcher matcher = CharacterGraphDecoder.DIACRITICS_IGNORING_MATCHER;
    Assert.assertEquals("iıî", new String(matcher.matches('i')));
    Assert.assertEquals("ıiî", new String(matcher.matches('ı')));
    Assert.assertEquals("uüû", new String(matcher.matches('u')));
    Assert.assertEquals("İIÎ", new String(matcher.matches('İ')));
    Assert.assertEquals("IİÎ", new String(matcher.matches('I')));
    Assert.assertEquals("UÜÛ", new String(matcher.matches('U')));
    Assert.assertEquals("SŞ", new String(matcher.matches('S')));
    Assert.assertEquals("OÖ", new String(matcher.matches('O')));
    // Verify Ö was not accidentally mapped to Ş.
    Assert.assertEquals("Ö", new String(matcher.matches('Ö')));
  }

  @Test
  public void diacriticsIgnoringMultiCharAndTypoTest() {
    CharacterGraphDecoder decoder = new CharacterGraphDecoder(1);
    decoder.addWords("sıkıntı", "güldüm", "kâğıt", "sükût", "şiî");
    CharacterGraphDecoder.CharMatcher matcher = CharacterGraphDecoder.DIACRITICS_IGNORING_MATCHER;

    assertContainsAll(decoder.getSuggestionsWithScores("sikinti", matcher), "sıkıntı");
    assertContainsAll(decoder.getSuggestionsWithScores("sikint", matcher), "sıkıntı");
    assertContainsAll(decoder.getSuggestionsWithScores("guldum", matcher), "güldüm");
    assertContainsAll(decoder.getSuggestionsWithScores("guldm", matcher), "güldüm");
    assertContainsAll(decoder.getSuggestionsWithScores("kagit", matcher), "kâğıt");
    assertContainsAll(decoder.getSuggestionsWithScores("sukut", matcher), "sükût");
    assertContainsAll(decoder.getSuggestionsWithScores("sii", matcher), "şiî");
  }

  @Test
  public void processStripsApostropheAndPeriodTest() {
    CharacterGraphDecoder decoder = new CharacterGraphDecoder(1);
    decoder.addWords("ankara'da", "istanbul’da", "dr.");
    Assert.assertTrue(decoder.decode("ankarada").contains("ankarada"));
    Assert.assertTrue(decoder.decode("ankara'da").contains("ankarada"));
    Assert.assertTrue(decoder.decode("istanbulda").contains("istanbulda"));
    Assert.assertTrue(decoder.decode("dr").contains("dr"));
  }

  @Test
  public void stemEndingBoundaryTranspositionTest() {
    TurkishMorphology morphology = TurkishMorphology.builder()
        .setLexicon("bakmak", "gelmek", "kitap", "görmek")
        .build();
    List<String> endings = Lists.newArrayList("acak", "ecek", "lar", "düm");
    StemEndingGraph graph = new StemEndingGraph(morphology, endings);
    CharacterGraphDecoder decoder = new CharacterGraphDecoder(graph.stemGraph);
    CharacterGraphDecoder.CharMatcher matcher = CharacterGraphDecoder.DIACRITICS_IGNORING_MATCHER;

    // Transposition right across the stem-ending epsilon boundary:
    assertContainsAll(decoder.getSuggestionsWithScores("baakcak"), "bakacak");
    assertContainsAll(decoder.getSuggestionsWithScores("geelcek"), "gelecek");
    assertContainsAll(decoder.getSuggestionsWithScores("kitalpar"), "kitaplar");

    // Same boundary transposition combined with diacritics-ignoring matching:
    assertContainsAll(decoder.getSuggestionsWithScores("gorudm", matcher), "gördüm");

    // Word-final transposition in stem+ending decoding:
    assertContainsAll(decoder.getSuggestionsWithScores("bakacka"), "bakacak");
  }
}
