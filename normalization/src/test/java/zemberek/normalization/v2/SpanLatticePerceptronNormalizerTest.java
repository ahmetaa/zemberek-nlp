package zemberek.normalization.v2;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import org.junit.AfterClass;
import org.junit.Assert;
import org.junit.BeforeClass;
import org.junit.Test;
import zemberek.lm.compression.MultiFileUncompressedLm;
import zemberek.lm.compression.SmoothLm;
import zemberek.lm.compression.UncompressedToSmoothLmConverter;
import zemberek.morphology.TurkishMorphology;
import zemberek.morphology.morphotactics.InformalTurkishMorphotactics;
import zemberek.normalization.deasciifier.latticedeasciifier.QuantizedWeightTable;
import zemberek.normalization.v2.NormV2Types.CasingShape;
import zemberek.normalization.v2.NormV2Types.SentenceLattice;
import zemberek.normalization.v2.NormV2Types.SpanArc;

public class SpanLatticePerceptronNormalizerTest {

  private static Path tempDir;
  private static TurkishMorphology morphology;
  private static SpanCandidateGenerator standaloneGenerator;

  @BeforeClass
  public static void setUpClass() throws IOException {
    tempDir = Files.createTempDirectory("zemberek-span-lattice-v2-test");
    morphology = TurkishMorphology.createWithDefaults();

    Path arpaPath = tempDir.resolve("tiny.arpa");
    Files.write(
        arpaPath,
        List.of(
            "\\data\\",
            "ngram 1=12",
            "ngram 2=4",
            "",
            "\\1-grams:",
            "-5.0000 <unk>\t0.0",
            "-1.0000 </s>\t0.0",
            "-1.0000 <s>\t-0.1",
            "-1.5000 selam\t-0.1",
            "-1.5000 bugün\t-0.1",
            "-1.5000 geliyor\t-0.1",
            "-1.5000 musun\t-0.1",
            "-1.6000 alınır\t-0.1",
            "-1.6000 mı\t-0.1",
            "-2.2000 mi\t-0.1",
            "-1.8000 normal\t-0.1",
            "-1.8000 sitedeki\t-0.1",
            "",
            "\\2-grams:",
            "-0.6000 selam bugün",
            "-0.5000 geliyor musun",
            "-0.4000 alınır mı",
            "-0.5000 normal mi",
            "",
            "\\end\\"),
        StandardCharsets.UTF_8);

    Path lmBuildDir = tempDir.resolve("lm-build");
    Files.createDirectories(lmBuildDir);
    Path slmPath = tempDir.resolve("tiny.slm");
    File uncompressedDir =
        MultiFileUncompressedLm.generate(arpaPath.toFile(), lmBuildDir.toFile(), "utf-8", 4)
            .getLmDir();
    UncompressedToSmoothLmConverter converter =
        new UncompressedToSmoothLmConverter(slmPath.toFile(), lmBuildDir.toFile());
    converter.convertSmall(
        uncompressedDir, new UncompressedToSmoothLmConverter.NgramDataBlock(16, 16, 16));
    SmoothLm tinyLm = SmoothLm.builder(slmPath).logBase(Math.E).build();

    standaloneGenerator =
        new SpanCandidateGenerator(
            morphology,
            new CompactStemEndingSpellChecker(morphology),
            tinyLm,
            NormalizationKnowledge.empty());
  }

  @AfterClass
  public static void tearDownClass() throws IOException {
    if (tempDir != null && Files.exists(tempDir)) {
      try (var walk = Files.walk(tempDir)) {
        walk.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
      }
    }
  }

  @Test
  public void standaloneRuntimeNormalizerRunsWithoutExternalData() {
    float[] dense = new float[SpanLatticePerceptronNormalizer.DENSE_DIM];
    dense[0] = 0.5f; // F_SMOOTH_FWD2
    dense[3] = 1.2f; // F_SMOOTH_SPAN_LLR
    dense[9] = 1.5f; // F_SUFFIX_PRECISION
    dense[10] = -0.8f; // F_EDIT_COST
    dense[19] = 2.0f; // F_QUESTION_VOWEL_HARMONY
    QuantizedWeightTable sparse =
        QuantizedWeightTable.build(new long[] {1L, 2L}, new float[] {0.1f, -0.1f}, 16);

    SpanLatticePerceptronNormalizer normalizer =
        new SpanLatticePerceptronNormalizer(standaloneGenerator, dense, sparse);

    Assert.assertEquals("Selam bugün geliyor musun?", normalizer.normalize("Slm bugun geliyomusun?"));
    Assert.assertEquals("Bu sistem alınır mı?", normalizer.normalize("Bu sistem alınır mi?"));
    Assert.assertEquals("normal mi", normalizer.normalize("normal mi"));
  }

  @Test
  public void contextualTruecasingAndLatticeCandidatesWork() {
    NormalizationKnowledge k = NormalizationKnowledge.empty();
    Assert.assertEquals(
        "Dr.", k.truecase("dr.", CasingShape.UPPER, "DR.", false, false, morphology));
    Assert.assertEquals(
        "vb.", k.truecase("vb.", CasingShape.UPPER, "VB.", false, false, morphology));
    Assert.assertEquals(
        "4K", k.truecase("4k", CasingShape.LOWER, "4k", false, false, morphology));
    Assert.assertEquals(
        "Nisan",
        k.truecase(
            "nisan",
            CasingShape.LOWER,
            "nisan",
            false,
            false,
            morphology,
            NormalizationKnowledge.CTX_ADJ_DATE_NUM));
    Assert.assertEquals(
        "nisan", k.truecase("nisan", CasingShape.LOWER, "nisan", false, false, morphology, 0));

    SentenceLattice lat =
        standaloneGenerator.buildLattice("Çok güzel :D Sitedeki ürünler 16-18 mayıs");
    boolean sawSitedekiCap = false;
    boolean sawMayisCap = false;
    for (List<SpanArc> slot : lat.outgoing()) {
      for (SpanArc a : slot) {
        if ("Sitedeki".equals(a.normSurface)) {
          sawSitedekiCap = true;
        }
        if ("Mayıs".equals(a.normSurface)) {
          sawMayisCap = true;
        }
      }
    }
    Assert.assertTrue("Post-emoticon uppercase word should stay capitalized", sawSitedekiCap);
    Assert.assertTrue("Month after numeric date range should capitalize", sawMayisCap);
  }

  @Test
  public void bundledDefaultModelNormalizesNoisyTurkishOutOfTheBox() throws IOException {
    SpanLatticePerceptronNormalizer loaded =
        SpanLatticePerceptronNormalizer.createWithDefaults(morphology);

    Assert.assertTrue(loaded.activeSparseFeatureCount() > 100_000);
    Assert.assertEquals("Selam bugün geliyor musun :)", loaded.normalize("Slm bugun geliyomusun :)"));
    Assert.assertEquals("Bu sistem alınır mı?", loaded.normalize("Bu sistem alınır mi?"));
    Assert.assertEquals(
        "yarın ben de geleceğim ama saat 7'de orada olur musun bilmiyorum",
        loaded.normalize("yarın bende gelicem ama saat 7 de orda olurmusun bilmiyom"));
    Assert.assertEquals(
        "Selam bugün geliyor musun? Yarın 14'te görüşürüz.",
        loaded.normalize("Slm bugun geliyomusun? yarin 14te gorusuruz."));
    Assert.assertEquals(
        "Ürün harika. Çok beğendim.",
        loaded.normalize("urun harika. cok begendim."));

    // Clean diacritic restoration on vulgar ASCII homograph vs never synthesizing vulgar words
    Assert.assertEquals("elmanın suyunu sık.", loaded.normalize("elmanin suyunu sik."));
    Assert.assertEquals("elbise çok şık duruyor.", loaded.normalize("elbise cok sik duruyor."));
    Assert.assertEquals("çok canım sıkıldı.", loaded.normalize("cok canim sikildi."));
    Assert.assertEquals("asansörde sıkıştık.", loaded.normalize("asansorde sikistik."));
    Assert.assertEquals("Çocuğun kemerini sık.", loaded.normalize("Çocuğun kemerini sik."));
    Assert.assertEquals("bok gibi olmuş.", loaded.normalize("bok gibi olmus."));

    String nonVulgarOut =
        loaded.normalize("orosp pezevnk sikmk gotun tasak boook.").toLowerCase(java.util.Locale.forLanguageTag("tr"));
    for (String banned : new String[] {"orospu", "pezevenk", "sikmek", "götün", "taşak", "bok"}) {
      Assert.assertFalse(
          "Normalizer must not synthesize vulgar word '" + banned + "' in '" + nonVulgarOut + "'",
          nonVulgarOut.contains(banned));
    }
  }

  @Test
  public void latticeMorphologySupportSharesInformalMorphotactics() {
    var support = new LatticeMorphologySupport(morphology, NormalizationKnowledge.empty());
    var exact = support.exactInformalMorphology;
    var ascii = support.informalAsciiMorphology;
    Assert.assertTrue(exact.getMorphotactics() instanceof InformalTurkishMorphotactics);
    Assert.assertSame(exact.getMorphotactics(), ascii.getMorphotactics());
    Assert.assertNotSame(morphology.getMorphotactics(), exact.getMorphotactics());
    Assert.assertEquals(0, exact.analyze("Xyzqwert'in").analysisCount());
    Assert.assertEquals(0, ascii.analyze("Xyzqwert'in").analysisCount());

    TurkishMorphology informalStrict = TurkishMorphology.builder()
        .setLexicon("gelmek", "yapmak").useInformalAnalysis().disableCache().build();
    var shared = new LatticeMorphologySupport(informalStrict, NormalizationKnowledge.empty());
    Assert.assertSame(
        informalStrict.getMorphotactics(), shared.exactInformalMorphology.getMorphotactics());
    Assert.assertSame(
        informalStrict.getMorphotactics(), shared.informalAsciiMorphology.getMorphotactics());
    Assert.assertEquals("geleceğim", shared.firstExactInformalOrNull("gelicem", "gelicem"));
    Assert.assertEquals("yapacağım", shared.realizeValidWordOrNull("yapicam"));
  }
}
