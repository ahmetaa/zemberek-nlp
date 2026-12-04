package zemberek.examples.ner;

import java.io.IOException;
import zemberek.morphology.TurkishMorphology;
import zemberek.ner.EntityRecognitionResult;
import zemberek.ner.EntitySpan;
import zemberek.ner.TurkishNer;

/**
 * Demonstrates Turkish Named Entity Recognition using the bundled default neural IDCNN-CRF +
 * structured entity recognizer ({@link TurkishNer#createWithDefaults(TurkishMorphology)}).
 */
public class RecognizeEntities {

  public static void main(String[] args) throws IOException {
    TurkishMorphology morphology = TurkishMorphology.createWithDefaults();
    TurkishNer ner = TurkishNer.createWithDefaults(morphology);

    String[] sentences = {
        "Prof. Dr. Cahit Arf, 15 Ekim 1962'de ODTÜ'de 500 TL burs duyurdu.",
        "29 Mayıs Üniversitesi saat 14.30'da https://zemberek.dev adresinden açıklama yaptı.",
        "Mustafa Kemal Atatürk, 29 Ekim 1923'te Ankara'da Türkiye Cumhuriyeti'ni ilan etti.",
        "TBMM'de dün görüşülen yasa teklifi 250 milyon TL bütçeyle kabul edildi."
    };

    for (String sentence : sentences) {
      EntityRecognitionResult result = ner.recognize(sentence);
      System.out.println("\nSentence: " + sentence);
      for (EntitySpan entity : result.entities()) {
        System.out.printf(
            "  %-8s %-28s (conf=%.2f, %s, chars=%d..%d)%n",
            entity.type(),
            entity.text(),
            entity.confidence(),
            entity.structured() ? "structured" : "neural",
            entity.charStart(),
            entity.charEnd());
      }
    }
  }
}
