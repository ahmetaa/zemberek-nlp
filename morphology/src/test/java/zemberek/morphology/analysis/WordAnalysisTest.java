package zemberek.morphology.analysis;

import java.util.ArrayList;
import java.util.List;
import org.junit.Assert;
import org.junit.Test;
import zemberek.morphology.TurkishMorphology;

public class WordAnalysisTest {

  @Test
  public void analysisResultsListIsImmutableAndDefensivelyCopied() {
    SingleAnalysis unknown = SingleAnalysis.unknown("xyz");
    List<SingleAnalysis> source = new ArrayList<>();
    source.add(unknown);

    WordAnalysis wa = new WordAnalysis("xyz", source);
    source.clear();
    Assert.assertEquals(1, wa.analysisCount());
    Assert.assertThrows(UnsupportedOperationException.class, () -> wa.getAnalysisResults().clear());

    TurkishMorphology morphology = TurkishMorphology.builder().setLexicon("kitap").build();
    WordAnalysis cached = morphology.analyze("kitap");
    Assert.assertThrows(
        UnsupportedOperationException.class, () -> cached.getAnalysisResults().clear());
    Assert.assertEquals(1, morphology.analyze("kitap").analysisCount());
  }
}
