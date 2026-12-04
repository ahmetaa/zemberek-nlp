package zemberek.ner;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;
import zemberek.tokenization.Token;
import zemberek.tokenization.TurkishTokenizer;

public class StructuredEntityDetectorTest {

  private final StructuredEntityDetector detector = new StructuredEntityDetector();

  @Test
  public void detectsDatesTimesMoneyPercentUrlEmail() {
    String sentence =
        "Toplantı 29 Mayıs 1453 saat 14.30'da https://zemberek.dev ve info@example.com "
            + "adreslerinde %25 indirimle 1,5 milyar dolar bütçeyle yapıldı.";
    List<Token> tokens = TurkishTokenizer.DEFAULT.tokenize(sentence);
    List<EntitySpan> spans = detector.detect(sentence, tokens);

    assertHasEntity(spans, "DATE", "29 Mayıs 1453");
    assertHasEntity(spans, "TIME", "14.30'da");
    assertHasEntity(spans, "URL", "https://zemberek.dev");
    assertHasEntity(spans, "EMAIL", "info@example.com");
    assertHasEntity(spans, "PERCENT", "%25");
    assertHasEntity(spans, "MONEY", "1,5 milyar dolar");

    for (EntitySpan span : spans) {
      assertTrue(span.structured());
      assertEquals(span.text(), sentence.substring(span.charStart(), span.charEnd()));
    }
  }

  @Test
  public void detectsTurkishNumericDatesAndCurrencyVariants() {
    String sentence =
        "15.03.2026 tarihinde yüzde 12,5 artışla 250 TL ve 100 Türk lirası ödendi, Mayıs 2026'da bitecek.";
    List<Token> tokens = TurkishTokenizer.DEFAULT.tokenize(sentence);
    List<EntitySpan> spans = detector.detect(sentence, tokens);

    assertHasEntity(spans, "DATE", "15.03.2026");
    assertHasEntity(spans, "PERCENT", "yüzde 12,5");
    assertHasEntity(spans, "MONEY", "250 TL");
    assertHasEntity(spans, "MONEY", "100 Türk lirası");
    assertHasEntity(spans, "DATE", "Mayıs 2026'da");
  }

  @Test
  public void mergePreservesMultiTokenNeuralOrgOverDate() {
    String sentence = "29 Mayıs Üniversitesi 15 Ekim 2026'da konferans düzenliyor.";
    List<Token> tokens = TurkishTokenizer.DEFAULT.tokenize(sentence);
    List<EntitySpan> structured = detector.detect(sentence, tokens);
    // Detector finds both "29 Mayıs" and "15 Ekim 2026'da" as DATE
    assertHasEntity(structured, "DATE", "29 Mayıs");
    assertHasEntity(structured, "DATE", "15 Ekim 2026'da");

    // Neural model recognizes "29 Mayıs Üniversitesi" (tokens 0..3) as ORG
    EntitySpan neuralOrg = new EntitySpan(
        "ORG",
        "29 Mayıs Üniversitesi",
        tokens.get(0).start,
        tokens.get(2).end + 1,
        0,
        3,
        0.95f,
        false);

    List<EntitySpan> merged = StructuredEntityDetector.mergeEntities(List.of(neuralOrg), structured);
    assertEquals(2, merged.size());
    assertEquals("ORG", merged.get(0).type());
    assertEquals("29 Mayıs Üniversitesi", merged.get(0).text());
    assertEquals("DATE", merged.get(1).type());
    assertEquals("15 Ekim 2026'da", merged.get(1).text());
  }

  @Test
  public void urlAndEmailBeatSingleTokenNeuralMisclassification() {
    String sentence = "Detaylar https://example.org adresinde.";
    List<Token> tokens = TurkishTokenizer.DEFAULT.tokenize(sentence);
    List<EntitySpan> structured = detector.detect(sentence, tokens);
    EntitySpan wrongNeural = new EntitySpan(
        "ORG",
        "https://example.org",
        tokens.get(1).start,
        tokens.get(1).end + 1,
        1,
        2,
        0.6f,
        false);

    List<EntitySpan> merged =
        StructuredEntityDetector.mergeEntities(List.of(wrongNeural), structured);
    assertEquals(1, merged.size());
    assertEquals("URL", merged.get(0).type());
    assertTrue(merged.get(0).structured());
  }

  @Test
  public void singleTokenStructuredSpansBeatSingleTokenNeuralMisclassifications() {
    String sentence =
        "15.03.2026 saat 14.30'da %25 indirimle 100TL'lik, 250tl'ye ve 500€'ya ürün satıldı, oran % 2,4.";
    List<Token> tokens = TurkishTokenizer.DEFAULT.tokenize(sentence);
    List<EntitySpan> structured = detector.detect(sentence, tokens);

    assertHasEntity(structured, "DATE", "15.03.2026");
    assertHasEntity(structured, "TIME", "14.30'da");
    assertHasEntity(structured, "PERCENT", "%25");
    assertHasEntity(structured, "MONEY", "100TL'lik");
    assertHasEntity(structured, "MONEY", "250tl'ye");
    assertHasEntity(structured, "MONEY", "500€");
    assertHasEntity(structured, "PERCENT", "% 2,4");

    // Simulate single-token neural false positives overlapping 15.03.2026 and 100TL'lik
    EntitySpan dateSpan = structured.stream().filter(s -> s.type().equals("DATE")).findFirst().orElseThrow();
    EntitySpan neuralMistake = new EntitySpan(
        "MISC",
        dateSpan.text(),
        dateSpan.charStart(),
        dateSpan.charEnd(),
        dateSpan.tokenStart(),
        dateSpan.tokenEnd(),
        0.42f,
        false);

    List<EntitySpan> merged =
        StructuredEntityDetector.mergeEntities(List.of(neuralMistake), structured);
    assertHasEntity(merged, "DATE", "15.03.2026");
    assertTrue(merged.stream().noneMatch(s -> s.type().equals("MISC")));
  }

  private static void assertHasEntity(List<EntitySpan> spans, String type, String text) {
    boolean found = spans.stream()
        .anyMatch(s -> s.type().equals(type) && s.text().equals(text));
    assertTrue("Expected [" + type + " " + text + "] in " + spans, found);
  }
}
