package zemberek.ner;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.BeforeClass;
import org.junit.Test;
import zemberek.morphology.TurkishMorphology;

/**
 * Integration tests exercising the bundled default Turkish IDCNN-CRF NER model
 * ({@link TurkishNer#createWithDefaults(TurkishMorphology)}) end-to-end.
 */
public class TurkishNerIntegrationTest {

  private static TurkishMorphology morphology;
  private static TurkishNer ner;

  @BeforeClass
  public static void setup() throws Exception {
    morphology = TurkishMorphology.createWithDefaults();
    ner = TurkishNer.createWithDefaults(morphology);
  }

  @Test
  public void recognizesHybridNeuralAndStructuredEntities() {
    String sentence = "Prof. Dr. Cahit Arf, 15 Ekim 1962'de ODTÜ'de 500 TL burs duyurdu.";
    EntityRecognitionResult res = ner.recognize(sentence);
    assertNotNull(res);

    assertHasEntity(res.entities(), "PER", "Cahit Arf", false);
    assertHasEntity(res.entities(), "DATE", "15 Ekim 1962'de", true);
    assertHasEntity(res.entities(), "ORG", "ODTÜ'de", false);
    assertHasEntity(res.entities(), "MONEY", "500 TL", true);

    for (EntitySpan span : res.entities()) {
      assertEquals(span.text(), sentence.substring(span.charStart(), span.charEnd()));
      assertTrue(span.confidence() > 0f && span.confidence() <= 1f);
    }
  }

  @Test
  public void preservesMultiTokenOrgOverEmbeddedDate() {
    String sentence =
        "29 Mayıs Üniversitesi saat 14.30'da https://zemberek.dev adresinden açıklama yaptı.";
    EntityRecognitionResult res = ner.recognize(sentence);

    assertHasEntity(res.entities(), "ORG", "29 Mayıs Üniversitesi", false);
    assertHasEntity(res.entities(), "TIME", "14.30'da", true);
    assertHasEntity(res.entities(), "URL", "https://zemberek.dev", true);
    assertTrue(res.entitiesOfType("DATE").isEmpty());
  }

  @Test
  public void recognizesHistoricalNewsAndContactEntities() {
    EntityRecognitionResult r1 =
        ner.recognize("Mustafa Kemal Atatürk, 29 Ekim 1923'te Ankara'da Türkiye Cumhuriyeti'ni ilan etti.");
    assertHasEntity(r1.entities(), "PER", "Mustafa Kemal Atatürk", false);
    assertHasEntity(r1.entities(), "DATE", "29 Ekim 1923'te", true);
    assertHasEntity(r1.entities(), "LOC", "Ankara'da", false);

    EntityRecognitionResult r2 =
        ner.recognize("TBMM'de dün görüşülen yasa teklifi 250 milyon TL bütçeyle kabul edildi.");
    assertHasEntity(r2.entities(), "ORG", "TBMM'de", false);
    assertHasEntity(r2.entities(), "MONEY", "250 milyon TL", true);

    EntityRecognitionResult r3 =
        ner.recognize("Detaylı bilgi için ahmet@example.com adresine 12.05.2026 tarihine kadar yazabilirsiniz.");
    assertHasEntity(r3.entities(), "EMAIL", "ahmet@example.com", true);
    assertHasEntity(r3.entities(), "DATE", "12.05.2026", true);
  }

  @Test
  public void supportsNeuralOnlyParagraphAndLegacyNerSentenceInterop() {
    String para =
        "Orhan Pamuk 2006 yılında Nobel Edebiyat Ödülü'nü kazanarak Türkiye'ye büyük gurur yaşattı. "
            + "Apple İstanbul'da %15 indirimle 1.200 dolara yeni model tanıttı.";
    List<EntityRecognitionResult> results = ner.recognizeParagraph(para);
    assertEquals(2, results.size());
    assertHasEntity(results.get(0).entities(), "PER", "Orhan Pamuk", false);
    assertHasEntity(results.get(0).entities(), "LOC", "Türkiye'ye", false);
    assertHasEntity(results.get(1).entities(), "ORG", "Apple", false);
    assertHasEntity(results.get(1).entities(), "LOC", "İstanbul'da", false);
    assertHasEntity(results.get(1).entities(), "PERCENT", "%15", true);
    assertHasEntity(results.get(1).entities(), "MONEY", "1.200 dolara", true);

    // Neural-only mode disables structured layer
    EntityRecognitionResult neuralOnly =
        ner.withStructuredEntities(false).recognize("TBMM'de 250 milyon TL bütçe onaylandı.");
    assertHasEntity(neuralOnly.entities(), "ORG", "TBMM'de", false);
    assertTrue(neuralOnly.structuredEntities().isEmpty());

    // Legacy NerSentence interop
    NerSentence legacy = ner.findNamedEntities("Orhan Pamuk İstanbul'a gitti.");
    assertFalse(legacy.getNamedEntities().isEmpty());
    assertTrue(legacy.getNamedEntities().stream().anyMatch(ne -> ne.getType().equals("PER")));
    assertTrue(legacy.getNamedEntities().stream().anyMatch(ne -> ne.getType().equals("LOC")));
  }

  private static void assertHasEntity(
      List<EntitySpan> spans, String type, String text, boolean structured) {
    boolean found = spans.stream()
        .anyMatch(s -> s.type().equals(type) && s.text().equals(text) && s.structured() == structured);
    assertTrue(
        "Expected [" + type + " " + text + ", structured=" + structured + "] in " + spans, found);
  }
}
