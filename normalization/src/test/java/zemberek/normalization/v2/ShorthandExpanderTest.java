package zemberek.normalization.v2;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.Assert;
import org.junit.Test;
import zemberek.morphology.TurkishMorphology;
import zemberek.morphology.analysis.AnalysisCache;
import zemberek.normalization.v2.NormalizationKnowledge.CharPhonotacticModel;
import zemberek.normalization.v2.NormalizationKnowledge.CleanWordLm;
import zemberek.normalization.v2.SpanCandidateGenerator.SlotDraftBuilder;

public class ShorthandExpanderTest {

  private static Set<String> expand(
      ShorthandExpander expander,
      NormalizationKnowledge knowledge,
      LatticeMorphologySupport support,
      String token) {
    SlotDraftBuilder slot =
        new SlotDraftBuilder(
            NormV2Types.spanTokenize(token).get(0), false, false, knowledge, support);
    expander.addCandidates(slot);
    return slot.values().stream().map(d -> d.normLower).collect(Collectors.toSet());
  }

  @Test
  public void filtersVulgarSkeletonCandidatesLazilyWithoutEagerCacheWarmup() {
    TurkishMorphology morph =
        TurkishMorphology.builder()
            .setLexicon("bilgisayar", "pezevenk [A:Vulgar]", "sürtük [A:Vulgar]", "sırtık")
            .setCache(AnalysisCache.builder().build())
            .build();
    NormalizationKnowledge knowledge =
        new NormalizationKnowledge(
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            List.of("pezevenk", "bilgisayar", "sürtükler", "sırtıklar", "sırtıkları", "sırtıklara"),
            CleanWordLm.empty(),
            CharPhonotacticModel.empty());
    LatticeMorphologySupport support = new LatticeMorphologySupport(morph, knowledge);
    ShorthandExpander expander = new ShorthandExpander(knowledge, support);

    Assert.assertTrue(
        "ShorthandExpander construction must not eagerly analyze shorthand words: "
            + morph.getCache(),
        morph.getCache().toString().startsWith("Cache(size: 0)"));

    Assert.assertEquals(Set.of(), expand(expander, knowledge, support, "pzvnk"));
    Assert.assertEquals(Set.of("bilgisayar"), expand(expander, knowledge, support, "blgsyr"));
    Assert.assertEquals(
        Set.of("sırtıklar", "sırtıkları", "sırtıklara"),
        expand(expander, knowledge, support, "srtklr"));
  }
}
