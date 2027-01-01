package zemberek.morphology.analysis;

import java.util.List;
import org.junit.Assert;
import org.junit.BeforeClass;
import org.junit.Test;
import zemberek.core.turkish.PrimaryPos;
import zemberek.core.turkish.SecondaryPos;
import zemberek.morphology.TurkishMorphology;

public class PronounMorphotacticsAndLexiconTest extends AnalyzerTestBase {

  private static TurkishMorphology defaultMorphology;

  @BeforeClass
  public static void setUpClass() {
    defaultMorphology = TurkishMorphology.createWithDefaults();
  }

  @Test
  public void noSpuriousDemonstrativeAdjectiveParses() {
    List<SingleAnalysis> olan = defaultMorphology.analyze("olan").getAnalysisResults();
    Assert.assertTrue(olan.stream().anyMatch(a -> a.getDictionaryItem().lemma.equals("olmak")));
    Assert.assertTrue(olan.stream().noneMatch(a -> a.getDictionaryItem().lemma.equals("o")));

    List<SingleAnalysis> omuzum = defaultMorphology.analyze("omuzum").getAnalysisResults();
    Assert.assertTrue(omuzum.stream().noneMatch(a -> a.getDictionaryItem().lemma.equals("o")));

    List<SingleAnalysis> odalar = defaultMorphology.analyze("odalar").getAnalysisResults();
    Assert.assertTrue(odalar.stream().noneMatch(a -> a.getDictionaryItem().lemma.equals("o")));

    List<SingleAnalysis> surada = defaultMorphology.analyze("şurada").getAnalysisResults();
    Assert.assertTrue(
        surada.stream()
            .noneMatch(
                a ->
                    a.getDictionaryItem().lemma.equals("şu")
                        && a.getDictionaryItem().primaryPos == PrimaryPos.Adjective));

    // Determiner and Pronoun entries remain intact.
    List<SingleAnalysis> o = defaultMorphology.analyze("o").getAnalysisResults();
    Assert.assertTrue(
        o.stream().anyMatch(a -> a.getDictionaryItem().primaryPos == PrimaryPos.Determiner));
    Assert.assertTrue(
        o.stream()
            .anyMatch(a -> a.getDictionaryItem().secondaryPos == SecondaryPos.DemonstrativePron));
    Assert.assertTrue(
        o.stream().anyMatch(a -> a.getDictionaryItem().secondaryPos == SecondaryPos.PersonalPron));

    List<SingleAnalysis> su = defaultMorphology.analyze("şu").getAnalysisResults();
    Assert.assertTrue(
        su.stream().anyMatch(a -> a.getDictionaryItem().primaryPos == PrimaryPos.Determiner));
    Assert.assertTrue(
        su.stream()
            .anyMatch(a -> a.getDictionaryItem().secondaryPos == SecondaryPos.DemonstrativePron));
  }

  @Test
  public void questionPronounP2pl() {
    AnalysisTester tester =
        getTester("kim [P:Pron,Ques]", "ne [P:Pron,Ques]", "nere [P:Pron,Ques]");
    tester.expectAny("neyiniz", matchesTailLex("Pron + A3sg + P2pl"));
    tester.expectSingle("neyinize", matchesTailLex("Pron + A3sg + P2pl + Dat"));
    tester.expectAny("kiminiz", matchesTailLex("Pron + A3sg + P2pl"));
    tester.expectSingle("kiminizde", matchesTailLex("Pron + A3sg + P2pl + Loc"));
    tester.expectAny("nereniz", matchesTailLex("Pron + A3sg + P2pl"));
    tester.expectAny("neleriniz", matchesTailLex("Pron + A3pl + P2pl"));
    tester.expectAny("kimleriniz", matchesTailLex("Pron + A3pl + P2pl"));

    Assert.assertTrue(hasMatch(defaultMorphology.analyze("neyiniz"), "ne", "Pron + A3sg + P2pl"));
    Assert.assertTrue(hasMatch(defaultMorphology.analyze("kiminiz"), "kim", "Pron + A3sg + P2pl"));
  }

  @Test
  public void falanFalancaBerikiPronounsInDefaultLexicon() {
    Assert.assertTrue(
        defaultMorphology.analyze("falan").getAnalysisResults().stream()
            .anyMatch(a -> a.getDictionaryItem().id.equals("falan_Pron_Pers")));
    Assert.assertTrue(hasMatch(defaultMorphology.analyze("falana"), "falan", "Pron + A3sg + Dat"));

    Assert.assertTrue(
        defaultMorphology.analyze("falanca").getAnalysisResults().stream()
            .anyMatch(a -> a.getDictionaryItem().id.equals("falanca_Pron_Pers")));
    Assert.assertTrue(
        hasMatch(defaultMorphology.analyze("falancaya"), "falanca", "Pron + A3sg + Dat"));

    Assert.assertTrue(
        defaultMorphology.analyze("beriki").getAnalysisResults().stream()
            .anyMatch(a -> a.getDictionaryItem().id.equals("beriki_Pron_Quant")));
    Assert.assertTrue(
        hasMatch(defaultMorphology.analyze("berikini"), "beriki", "Pron + A3sg + P3sg + Acc"));
    Assert.assertTrue(
        hasMatch(defaultMorphology.analyze("berikiler"), "beriki", "Pron + A3pl"));
  }

  @Test
  public void pronounGenitiveRelProducesPronounIncludingBen() {
    AnalysisTester tester =
        getTester(
            "ben [P:Pron,Pers]",
            "sen [P:Pron,Pers]",
            "o [P:Pron,Pers]",
            "biz [P:Pron,Pers]",
            "siz [P:Pron,Pers]",
            "bu [P:Pron,Demons]",
            "kim [P:Pron,Ques]");
    tester.expectSingle("benimki", matchesTailLex("Pron + A1sg + Gen + Rel + Pron + A3sg"));
    tester.expectSingle("benimkini", matchesTailLex("Pron + A1sg + Gen + Rel + Pron + A3sg + Acc"));
    tester.expectSingle("benimkiler", matchesTailLex("Pron + A1sg + Gen + Rel + Pron + A3pl"));
    tester.expectSingle("seninki", matchesTailLex("Pron + A2sg + Gen + Rel + Pron + A3sg"));
    tester.expectSingle("seninkini", matchesTailLex("Pron + A2sg + Gen + Rel + Pron + A3sg + Acc"));
    tester.expectSingle("onunki", matchesTailLex("Pron + A3sg + Gen + Rel + Pron + A3sg"));
    tester.expectSingle("bizimki", matchesTailLex("Pron + A1pl + Gen + Rel + Pron + A3sg"));
    tester.expectSingle("sizinki", matchesTailLex("Pron + A2pl + Gen + Rel + Pron + A3sg"));
    tester.expectSingle("bununki", matchesTailLex("Pron + A3sg + Gen + Rel + Pron + A3sg"));
    tester.expectSingle("kiminki", matchesTailLex("Pron + A3sg + Gen + Rel + Pron + A3sg"));

    Assert.assertTrue(
        hasMatch(
            defaultMorphology.analyze("benimkiler"),
            "ben",
            "Pron + A1sg + Gen + Rel + Pron + A3pl"));

    List<SingleAnalysis> simdikiler = defaultMorphology.analyze("şimdikiler").getAnalysisResults();
    Assert.assertTrue(
        "şimdikiler should not have a redundant lexicalized noun lemma",
        simdikiler.stream().noneMatch(a -> a.getDictionaryItem().lemma.equals("şimdikiler")));
    Assert.assertTrue(
        hasMatch(
            defaultMorphology.analyze("şimdikiler"),
            "şimdi",
            "Noun + A3sg + Rel + Adj + Zero + Noun + A3pl"));
  }

  @Test
  public void pronounPastCopulaDevoicing() {
    AnalysisTester tester =
        getTester("herkes [P:Pron,Quant]", "ben [P:Pron,Pers]", "o [P:Pron,Pers]");
    tester.expectSingle("herkesti", matchesTailLex("Pron + A3pl + Zero + Verb + Past + A3sg"));
    tester.expectSingle("herkestik", matchesTailLex("Pron + A3pl + Zero + Verb + Past + A1pl"));
    tester.expectSingle("herkestiler", matchesTailLex("Pron + A3pl + Zero + Verb + Past + A3pl"));
    tester.expectFail("herkesdi");
    tester.expectSingle("bendim", matchesTailLex("Pron + A1sg + Zero + Verb + Past + A1sg"));
    tester.expectSingle("onlardı", matchesTailLex("Pron + A3pl + Zero + Verb + Past + A3sg"));
  }

  @Test
  public void pronounCopulaNumberAgreement() {
    AnalysisTester tester = getTester(
        "ben [P:Pron,Pers]",
        "sen [P:Pron,Pers]",
        "biz [P:Pron,Pers]",
        "siz [P:Pron,Pers]",
        "kendi [P:Pron,Reflex]");

    // Same-person nominative number mismatches are rejected
    tester.expectFail(
        "sensiniz", "sendiniz", "senmişsiniz", "senseniz",
        "sizsin", "sizdin", "sizmişsin", "sizsen",
        "beniz", "bendik", "benmişiz", "bensek",
        "bizdim", "bizmişim", "bizsem");
    // "bizim" is only genitive, not A1sg copula
    tester.expectSingle("bizim", matchesTailLex("Pron + A1pl + Gen"));

    // Cross-person predicative nominative pronouns stay valid
    tester.expectSingle("senim", matchesTailLex("Pron + A2sg + Zero + Verb + Pres + A1sg"));
    tester.expectSingle("sendim", matchesTailLex("Pron + A2sg + Zero + Verb + Past + A1sg"));
    tester.expectSingle("bensin", matchesTailLex("Pron + A1sg + Zero + Verb + Pres + A2sg"));
    tester.expectSingle("bendin", matchesTailLex("Pron + A1sg + Zero + Verb + Past + A2sg"));
    tester.expectSingle("bizsiniz", matchesTailLex("Pron + A1pl + Zero + Verb + Pres + A2pl"));
    tester.expectSingle("bizdiniz", matchesTailLex("Pron + A1pl + Zero + Verb + Past + A2pl"));
    tester.expectSingle("siziz", matchesTailLex("Pron + A2pl + Zero + Verb + Pres + A1pl"));
    tester.expectSingle("sizdik", matchesTailLex("Pron + A2pl + Zero + Verb + Past + A1pl"));

    // Same-person matching-number nominative and reflexive forms stay valid
    tester.expectAny("benim", matchesTailLex("Pron + A1sg + Zero + Verb + Pres + A1sg"));
    tester.expectSingle("sensin", matchesTailLex("Pron + A2sg + Zero + Verb + Pres + A2sg"));
    tester.expectSingle("biziz", matchesTailLex("Pron + A1pl + Zero + Verb + Pres + A1pl"));
    tester.expectSingle("sizsiniz", matchesTailLex("Pron + A2pl + Zero + Verb + Pres + A2pl"));
    tester.expectSingle("kendinizsiniz", matchesTailLex("Pron + A2pl + P2pl + Zero + Verb + Pres + A2pl"));
    tester.expectSingle("kendinizseniz", matchesTailLex("Pron + A2pl + P2pl + Zero + Verb + Cond + A2pl"));

    // Oblique copulas (including sendeyiz, bendeyiz, sendesiniz, bizdeyim) are valid
    tester.expectSingle("sendeyim", matchesTailLex("Pron + A2sg + Loc + Zero + Verb + Pres + A1sg"));
    tester.expectSingle("sendeyiz", matchesTailLex("Pron + A2sg + Loc + Zero + Verb + Pres + A1pl"));
    tester.expectSingle("sendesiniz", matchesTailLex("Pron + A2sg + Loc + Zero + Verb + Pres + A2pl"));
    tester.expectSingle("bendeyiz", matchesTailLex("Pron + A1sg + Loc + Zero + Verb + Pres + A1pl"));
    tester.expectSingle("bendesin", matchesTailLex("Pron + A1sg + Loc + Zero + Verb + Pres + A2sg"));
    tester.expectSingle("bizdeyim", matchesTailLex("Pron + A1pl + Loc + Zero + Verb + Pres + A1sg"));
    tester.expectSingle("sizdesin", matchesTailLex("Pron + A2pl + Loc + Zero + Verb + Pres + A2sg"));
    tester.expectSingle("seninim", matchesTailLex("Pron + A2sg + Gen + Zero + Verb + Pres + A1sg"));
    tester.expectSingle("benimsin", matchesTailLex("Pron + A1sg + Gen + Zero + Verb + Pres + A2sg"));
    tester.expectSingle("benimsiniz", matchesTailLex("Pron + A1sg + Gen + Zero + Verb + Pres + A2pl"));
    tester.expectSingle("bizdensiniz", matchesTailLex("Pron + A1pl + Abl + Zero + Verb + Pres + A2pl"));
    tester.expectSingle("sizdeniz", matchesTailLex("Pron + A2pl + Abl + Zero + Verb + Pres + A1pl"));
    tester.expectSingle("sizinim", matchesTailLex("Pron + A2pl + Gen + Zero + Verb + Pres + A1sg"));
    tester.expectSingle("seninleyim", matchesTailLex("Pron + A2sg + Ins + Zero + Verb + Pres + A1sg"));
    tester.expectSingle("benimlesin", matchesTailLex("Pron + A1sg + Ins + Zero + Verb + Pres + A2sg"));
  }

  @Test
  public void resolvedPronounIdsAndQuantifierPronounsInDefaultLexicon() {
    // o_Pron_Demons_1 must support onunki, onsuz, onlu, onlarsız, onunla as Pron,Demons
    String[][] demonsCases = {
        {"onunki", "Pron + A3sg + Gen + Rel + Pron + A3sg"},
        {"onsuz", "Pron + A3sg + Without + Adj"},
        {"onlarsız", "Pron + A3pl + Without + Adj"},
        {"onlu", "Pron + A3sg + With + Adj"},
        {"onunla", "Pron + A3sg + Ins"},
    };
    for (String[] tc : demonsCases) {
      Assert.assertTrue(tc[0],
          hasMatchById(defaultMorphology.analyze(tc[0]), "o_Pron_Demons_1", tc[1]));
    }

    // Bare öbür and standalone topu ("Çocuk topu attı") must not leak as Pronoun in default lexicon
    Assert.assertTrue(
        defaultMorphology.analyze("öbür").getAnalysisResults().stream()
            .noneMatch(a -> a.getDictionaryItem().primaryPos == PrimaryPos.Pronoun));
    Assert.assertTrue(
        defaultMorphology.analyze("topu").getAnalysisResults().stream()
            .noneMatch(a -> a.getDictionaryItem().primaryPos == PrimaryPos.Pronoun));

    String[][] quantCases = {
        {"umum", "umum", "Pron + A3pl"},
        {"umuma", "umum", "Pron + A3pl + Dat"},
        {"umumda", "umum", "Pron + A3pl + Loc"},
        {"öbürü", "öbür", "Pron + A3sg + P3sg"},
        {"öbürüne", "öbür", "Pron + A3sg + P3sg + Dat"},
        {"öbüründe", "öbür", "Pron + A3sg + P3sg + Loc"},
        {"öbüründen", "öbür", "Pron + A3sg + P3sg + Abl"},
        {"öbürünün", "öbür", "Pron + A3sg + P3sg + Gen"},
        {"öbürüyle", "öbür", "Pron + A3sg + P3sg + Ins"},
        {"öbürleri", "öbür", "Pron + A3pl + P3pl"},
        {"öbürlerinde", "öbür", "Pron + A3pl + P3pl + Loc"},
        {"berikinde", "beriki", "Pron + A3sg + P3sg + Loc"},
        {"berikilerinde", "beriki", "Pron + A3pl + P3pl + Loc"},
        {"öbürkünde", "öbürkü", "Pron + A3sg + P3sg + Loc"},
        {"öbürkülerinde", "öbürkü", "Pron + A3pl + P3pl + Loc"},
        {"öteki", "öteki", "Pron + A3sg + P3sg"},
        {"ötekini", "öteki", "Pron + A3sg + P3sg + Acc"},
        {"ötekinde", "öteki", "Pron + A3sg + P3sg + Loc"},
        {"ötekiler", "öteki", "Pron + A3pl"},
        {"ötekilerinde", "öteki", "Pron + A3pl + P3pl + Loc"},
        {"yekdiğeri", "yekdiğeri", "Pron + A3sg + P3sg"},
        {"yekdiğerine", "yekdiğeri", "Pron + A3sg + P3sg + Dat"},
        {"yekdiğerinden", "yekdiğeri", "Pron + A3sg + P3sg + Abl"},
        {"kâffesi", "kâffesi", "Pron + A3pl + P3pl"},
        {"kâffesine", "kâffesi", "Pron + A3pl + P3pl + Dat"},
        {"kâffesinde", "kâffesi", "Pron + A3pl + P3pl + Loc"},
        {"diğeri", "diğeri", "Pron + A3sg + P3sg"},
        {"diğerinde", "diğeri", "Pron + A3sg + P3sg + Loc"},
        {"başkası", "başkası", "Pron + A3sg + P3sg"},
        {"başkasından", "başkası", "Pron + A3sg + P3sg + Abl"},
    };
    for (String[] tc : quantCases) {
      Assert.assertTrue(tc[0], hasMatch(defaultMorphology.analyze(tc[0]), tc[1], tc[2]));
    }
  }

  private boolean hasMatch(WordAnalysis analysis, String lemma, String lexicalTail) {
    return analysis.getAnalysisResults().stream()
        .anyMatch(
            a ->
                a.getDictionaryItem().lemma.equals(lemma)
                    && formatLexicalSequence(a).endsWith(lexicalTail));
  }

  private boolean hasMatchById(WordAnalysis analysis, String itemId, String lexicalTail) {
    return analysis.getAnalysisResults().stream()
        .anyMatch(
            a ->
                a.getDictionaryItem().id.equals(itemId)
                    && formatLexicalSequence(a).endsWith(lexicalTail));
  }
}
