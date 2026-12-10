package zemberek.morphology.analysis.mwe;

import java.util.List;
import org.junit.Assert;
import org.junit.BeforeClass;
import org.junit.Test;
import zemberek.core.turkish.PrimaryPos;
import zemberek.core.turkish.SecondaryPos;
import zemberek.morphology.TurkishMorphology;
import zemberek.morphology.analysis.AnalysisFormatters;
import zemberek.morphology.analysis.SentenceAnalysis;
import zemberek.morphology.analysis.SingleAnalysis;
import zemberek.morphology.analysis.WordAnalysis;
import zemberek.morphology.morphotactics.TurkishMorphotactics;

public class MultiWordExpressionTest {

  private static TurkishMorphology defaultMorphology;
  private static TurkishMorphology spanMorphology;
  private static TurkishMorphology mergeMorphology;

  @BeforeClass
  public static void setUp() {
    defaultMorphology = TurkishMorphology.createWithDefaults();
    spanMorphology = TurkishMorphology.builder()
        .useDefaultLexicon()
        .enableMultiWordExpressions() // defaults to MweMode.SPAN
        .build();
    mergeMorphology = TurkishMorphology.builder()
        .useDefaultLexicon()
        .enableMultiWordExpressions(MweMode.MERGE)
        .build();
  }

  private static SingleAnalysis assertFirstParse(
      TurkishMorphology morphology, String input, String expectedLemma) {
    var analysis = morphology.analyze(input);
    Assert.assertTrue("Expected valid analysis for: " + input, analysis.isCorrect());
    var first = analysis.getAnalysisResults().getFirst();
    Assert.assertEquals(expectedLemma, first.getDictionaryItem().lemma);
    return first;
  }

  private static List<String> tokenSurfaces(List<WordAnalysis> analyses) {
    return analyses.stream().map(WordAnalysis::getInput).toList();
  }

  @Test
  public void defaultBehaviorIsUnchangedWhenFlagIsOff() {
    Assert.assertNull(defaultMorphology.getMweAnalyzer());
    Assert.assertNotNull(spanMorphology.getMweAnalyzer());
    Assert.assertEquals(MweMode.SPAN, spanMorphology.getMweMode());
    Assert.assertEquals(MweMode.MERGE, mergeMorphology.getMweMode());

    Assert.assertEquals(
        List.of("Abur", "cuburlar", "yedik", "."),
        tokenSurfaces(defaultMorphology.analyzeSentence("Abur cuburlar yedik.")));
    Assert.assertTrue(
        defaultMorphology.analyzeAndDisambiguate("Abur cuburlar yedik.").getMweSpans().isEmpty());

    // MweMode.SPAN preserves 1-to-1 tokens while MweMode.MERGE collapses Layer-1 units.
    Assert.assertEquals(
        List.of("Abur", "cuburlar", "yedik", "."),
        tokenSurfaces(spanMorphology.analyzeSentence("Abur cuburlar yedik.")));
    Assert.assertEquals(
        List.of("Abur cuburlar", "yedik", "."),
        tokenSurfaces(mergeMorphology.analyzeSentence("Abur cuburlar yedik.")));
  }

  @Test
  public void defaultMweDictionaryLoadsCleanly() {
    var lex = MultiWordExpressionLexicon.getDefault();
    Assert.assertTrue("Expected starter entries in tr/mwe.dict", lex.size() >= 85);
    Assert.assertTrue(lex.getMaxTokenCount() >= 4);
  }

  @Test
  public void fixedReduplicationsBareInflectedAndMweType() {
    var bare = assertFirstParse(spanMorphology, "abur cubur", "abur cubur");
    Assert.assertEquals(PrimaryPos.Noun, bare.getPos());
    Assert.assertEquals(MweType.REDUP, bare.getMweType());
    Assert.assertTrue(bare.isMwe());

    // MERGE mode
    var sent = mergeMorphology.analyzeSentence("Abur cuburlardan uzak dur.");
    Assert.assertEquals(List.of("Abur cuburlardan", "uzak", "dur", "."), tokenSurfaces(sent));
    var sa = sent.getFirst().getAnalysisResults().getFirst();
    Assert.assertEquals("abur cubur", sa.getDictionaryItem().lemma);
    Assert.assertEquals(MweType.REDUP, sa.getMweType());
    Assert.assertEquals("abur cubur", sa.getStem());
    Assert.assertEquals("lardan", sa.getEnding());
    Assert.assertTrue(sa.containsMorpheme(TurkishMorphotactics.a3pl));
    Assert.assertTrue(sa.containsMorpheme(TurkishMorphotactics.abl));

    // SPAN mode rescues "cuburlardan" from dead-end [P:Dup] and emits MweSpan([0, 1])
    SentenceAnalysis spanSent = spanMorphology.analyzeAndDisambiguate("Abur cuburlardan uzak dur.");
    Assert.assertEquals(5, spanSent.size());
    Assert.assertFalse(spanSent.bestAnalysis().get(1).isUnknown());
    Assert.assertTrue(spanSent.bestAnalysis().get(1).containsMorpheme(TurkishMorphotactics.abl));
    Assert.assertEquals(1, spanSent.getMweSpans().size());
    MweSpan span = spanSent.getMweSpans().getFirst();
    Assert.assertEquals(MweType.REDUP, span.type());
    Assert.assertEquals("abur cubur", span.lemma());
    Assert.assertArrayEquals(new int[]{0, 1}, span.tokenIndices());

    assertFirstParse(spanMorphology, "çer çöpü", "çer çöp");
    Assert.assertFalse(spanMorphology.analyze("çer çöbü").isCorrect());
    assertFirstParse(spanMorphology, "abuk sabukluk", "abuk sabuk");
    Assert.assertFalse(spanMorphology.analyze("abuk sabuğu").isCorrect());
  }

  @Test
  public void spacedVerbDerivedCompoundsAndLiteralCollisionFiltering() {
    var sent = mergeMorphology.analyzeSentence("Gel gitler yaşıyor.");
    Assert.assertEquals(List.of("Gel gitler", "yaşıyor", "."), tokenSurfaces(sent));
    var sa = sent.getFirst().getAnalysisResults().getFirst();
    Assert.assertEquals("gel git", sa.getDictionaryItem().lemma);
    Assert.assertEquals(MweType.COMPOUND, sa.getMweType());
    Assert.assertEquals(PrimaryPos.Noun, sa.getPos());

    assertFirstParse(spanMorphology, "gel giti", "gel git");
    Assert.assertFalse(spanMorphology.analyze("gel gidi").isCorrect());

    Assert.assertEquals(
        List.of("Buraya", "gel", ",", "git", "!"),
        tokenSurfaces(mergeMorphology.analyzeSentence("Buraya gel, git!")));

    // In SPAN mode, literal imperative verbs ("hemen gel git") do NOT trigger a false Noun MWE span
    var literalImperatives =
        spanMorphology.analyzeAndDisambiguate("Marketten ekmek al, hemen gel git.");
    Assert.assertTrue(
        "Expected no false Noun MWE span on literal imperatives",
        literalImperatives.getMweSpans().isEmpty());

    var nominalSpan = spanMorphology.analyzeAndDisambiguate("Gel gitler yaşıyor.");
    Assert.assertEquals(1, nominalSpan.getMweSpans().size());
    Assert.assertEquals("gel git", nominalSpan.getMweSpans().getFirst().lemma());
  }

  @Test
  public void spacedCompoundP3sgWithDerivationAndDefaultFormatter() {
    var merged = mergeMorphology.analyzeAndDisambiguate("Hafta sonlarında kod adlı bir film izledik.");
    Assert.assertEquals(6, merged.size());
    var hs = merged.bestAnalysis().get(0);
    Assert.assertEquals("hafta sonu", hs.getDictionaryItem().lemma);
    Assert.assertEquals(MweType.COMPOUND, hs.getMweType());
    Assert.assertEquals(
        "[hafta sonu:Noun;Compound] hafta son:Noun+lar:A3pl+ı:P3sg+nda:Loc",
        AnalysisFormatters.DEFAULT.format(hs));

    var kodAdli = merged.bestAnalysis().get(1);
    Assert.assertEquals("kod adı", kodAdli.getDictionaryItem().lemma);
    Assert.assertEquals(MweType.COMPOUND, kodAdli.getMweType());
    Assert.assertTrue(kodAdli.containsMorpheme(TurkishMorphotactics.with));
    Assert.assertEquals(PrimaryPos.Adjective, kodAdli.getPos());

    var span = spanMorphology.analyzeAndDisambiguate("Hafta sonlarında kod adlı bir film izledik.");
    Assert.assertEquals(8, span.size());
    Assert.assertTrue(span.bestAnalysis().get(1).containsMorpheme(TurkishMorphotactics.p3sg));
    Assert.assertEquals(2, span.getMweSpans().size());
    Assert.assertEquals("hafta sonu", span.getMweSpans().get(0).lemma());
    Assert.assertArrayEquals(new int[]{0, 1}, span.getMweSpans().get(0).tokenIndices());
    Assert.assertEquals("kod adı", span.getMweSpans().get(1).lemma());
    Assert.assertArrayEquals(new int[]{2, 3}, span.getMweSpans().get(1).tokenIndices());

    Assert.assertFalse(spanMorphology.analyze("hafta sonuda").isCorrect());
    assertFirstParse(spanMorphology, "iş birliğine", "iş birliği");
    assertFirstParse(spanMorphology, "iş birlikleri", "iş birliği");
  }

  @Test
  public void longestMatchFixedFunctionWords() {
    var s3 = spanMorphology.analyzeAndDisambiguate("Bunun yanı sıra yeni kararlar alındı.");
    Assert.assertEquals(7, s3.size());
    Assert.assertEquals("bunun yanı sıra", s3.getMweSpans().getFirst().lemma());
    Assert.assertArrayEquals(new int[]{0, 1, 2}, s3.getMweSpans().getFirst().tokenIndices());

    var s2 = mergeMorphology.analyzeSentence("Kitabın yanı sıra defter aldım.");
    Assert.assertEquals("Kitabın", s2.get(0).getInput());
    Assert.assertEquals("yanı sıra", s2.get(1).getInput());
    Assert.assertEquals(
        PrimaryPos.PostPositive, s2.get(1).getAnalysisResults().getFirst().getPos());
  }

  @Test
  public void multiWordProperNounsSpacedHyphenatedAndAllCaps() {
    for (var expr : List.of("Runge Kutta'nın", "Runge-Kutta'nın", "Runge–Kutta’nın")) {
      var parse = assertFirstParse(spanMorphology, expr, "Runge Kutta");
      Assert.assertEquals(SecondaryPos.ProperNoun, parse.getDictionaryItem().secondaryPos);
      Assert.assertEquals(MweType.PROPER, parse.getMweType());
      Assert.assertTrue(parse.containsMorpheme(TurkishMorphotactics.gen));
    }

    assertFirstParse(spanMorphology, "Navier Stokes'un", "Navier Stokes");
    assertFirstParse(spanMorphology, "GAUSS SEIDEL'in", "Gauss Seidel");
    assertFirstParse(spanMorphology, "SRI LANKA'da", "Sri Lanka");
    assertFirstParse(spanMorphology, "Monte Carlo'ya", "Monte Carlo");
    assertFirstParse(spanMorphology, "New York'ta", "New York");
    assertFirstParse(spanMorphology, "Resmî Gazete'de", "Resmî Gazete");
    Assert.assertFalse(spanMorphology.analyze("Türk Dil Kurumu'ya").isCorrect());

    var bm = assertFirstParse(spanMorphology, "Birleşmiş Milletler'in", "Birleşmiş Milletler");
    Assert.assertTrue(bm.containsMorpheme(TurkishMorphotactics.a3pl));
  }

  @Test
  public void productiveMReduplicationInBothModesAndOptOut() {
    var merged = mergeMorphology.analyzeSentence("Kitap mitaplar aldık.");
    Assert.assertEquals(List.of("Kitap mitaplar", "aldık", "."), tokenSurfaces(merged));
    var sa = merged.getFirst().getAnalysisResults().getFirst();
    Assert.assertEquals("kitap mitap", sa.getDictionaryItem().lemma);
    Assert.assertEquals(MweType.PRODUCTIVE_M_REDUP, sa.getMweType());

    var span = spanMorphology.analyzeAndDisambiguate("Kitap mitaplar aldık.");
    Assert.assertEquals(4, span.size());
    Assert.assertFalse(span.bestAnalysis().get(1).isUnknown());
    Assert.assertTrue(span.bestAnalysis().get(1).containsMorpheme(TurkishMorphotactics.a3pl));
    Assert.assertEquals(1, span.getMweSpans().size());
    Assert.assertEquals(MweType.PRODUCTIVE_M_REDUP, span.getMweSpans().getFirst().type());
    Assert.assertEquals("kitap mitap", span.getMweSpans().getFirst().lemma());

    assertFirstParse(spanMorphology, "kitap mitabı", "kitap mitap");
    assertFirstParse(spanMorphology, "ekmek mekmekten", "ekmek mekmek");
    assertFirstParse(spanMorphology, "şehir mehri", "şehir mehir");

    Assert.assertEquals(4, mergeMorphology.analyzeSentence("Bu mu doğru?").size());
    Assert.assertEquals(4, mergeMorphology.analyzeSentence("Araba maraba geldi.").size());

    var dictOnly = TurkishMorphology.builder()
        .useDefaultLexicon()
        .enableMultiWordExpressions(
            MweConfig.builder()
                .mode(MweMode.MERGE)
                .enableProductiveMReduplication(false)
                .build())
        .build();
    Assert.assertEquals(4, dictOnly.analyzeSentence("Kitap mitaplar aldık.").size());
    Assert.assertEquals(3, dictOnly.analyzeSentence("Abur cuburlar yedik.").size());
  }

  @Test
  public void ignoreDiacriticsAndCustomDomainGazetteer() {
    var asciiMorph = TurkishMorphology.builder()
        .useDefaultLexicon()
        .ignoreDiacriticsInAnalysis()
        .enableMultiWordExpressions()
        .build();

    assertFirstParse(asciiMorph, "cer copu", "çer çöp");
    assertFirstParse(asciiMorph, "is birligine", "iş birliği");
    assertFirstParse(asciiMorph, "ote yandan", "öte yandan");
    assertFirstParse(asciiMorph, "Turk Dil Kurumu'na", "Türk Dil Kurumu");

    var customLex = MultiWordExpressionLexicon.builder()
        .addDefault()
        .addLines("Levenberg Marquardt [P:Noun, Prop; Pr:markart; Mwe:Proper]")
        .build();
    var customMorph = TurkishMorphology.builder()
        .useDefaultLexicon()
        .enableMultiWordExpressions(
            MweConfig.builder()
                .mode(MweMode.MERGE)
                .mweLexicon(customLex)
                .build())
        .build();

    var disamb = customMorph.analyzeAndDisambiguate(
        "Levenberg-Marquardt'la ve Runge Kutta'yla abur cubur problemleri çözdük.");
    Assert.assertEquals(7, disamb.size());
    Assert.assertEquals(
        "Levenberg Marquardt", disamb.bestAnalysis().get(0).getDictionaryItem().lemma);
    Assert.assertEquals(
        "Runge Kutta", disamb.bestAnalysis().get(2).getDictionaryItem().lemma);
    Assert.assertEquals(
        "abur cubur", disamb.bestAnalysis().get(3).getDictionaryItem().lemma);
    Assert.assertEquals(3, disamb.getMweSpans().size());
  }
}
