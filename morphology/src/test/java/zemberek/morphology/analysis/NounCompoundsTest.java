package zemberek.morphology.analysis;

import java.util.List;
import org.junit.Assert;
import org.junit.Test;
import zemberek.core.turkish.RootAttribute;

public class NounCompoundsTest extends AnalyzerTestBase {

  @Test
  public void incorrect1() {
    RuleBasedAnalyzer analyzer = getAnalyzer(
        "zeytin",
        "yağ",
        "zeytinyağı [A:CompoundP3sg; Roots:zeytin-yağ]");
    expectFail(analyzer, "zeytinyağ", "zeytinyağıya", "zeytinyağılar", "zeytinyağlar"
        , "zeytinyağya", "zeytinyağna", "zeytinyağda", "zeytinyağdan");
  }

  @Test
  public void incorrect2() {
    RuleBasedAnalyzer analyzer = getAnalyzer(
        "bal",
        "kabak",
        "balkabağı [A:CompoundP3sg; Roots:bal-kabak]");
    expectFail(analyzer, "balkabak", "balkabağa", "balkabakta", "balkabaktan");
  }

  @Test
  public void expectsResult() {
    RuleBasedAnalyzer analyzer = getAnalyzer(
        "zeytin",
        "yağ",
        "zeytinyağı [A:CompoundP3sg; Roots:zeytin-yağ]");
    expectSuccess(analyzer, "zeytinyağı", "zeytinyağına", "zeytinyağım", "zeytinyağlarıma");
  }

  @Test
  public void expectsResult2() {
    RuleBasedAnalyzer analyzer = getAnalyzer(
        "bal",
        "kabak",
        "balkabağı [A:CompoundP3sg; Roots:bal-kabak]");
    expectSuccess(analyzer, "balkabağı", "balkabakları", "balkabağına");
  }

  @Test
  public void mustHaveTwoResults() {
    RuleBasedAnalyzer analyzer = getAnalyzer(
        "zeytin",
        "yağ",
        "zeytinyağı [A:CompoundP3sg; Roots:zeytin-yağ]");

    expectSuccess(analyzer, 2, "zeytinyağı");
  }

  @Test
  public void resultDictionaryItemCannotBeDummy() {
    RuleBasedAnalyzer analyzer = getAnalyzer(
        "zeytin",
        "yağ",
        "zeytinyağı [A:CompoundP3sg; Roots:zeytin-yağ]");
    List<SingleAnalysis> analyses = analyzer.analyze("zeytinyağlı");
    Assert.assertEquals(1, analyses.size());
    SingleAnalysis a = analyses.get(0);
    Assert.assertTrue(!a.isUnknown());
    Assert.assertEquals("zeytinyağı", a.getDictionaryItem().lemma);
    Assert.assertFalse(a.getDictionaryItem().hasAttribute(RootAttribute.Dummy));
  }

  @Test
  public void nounConsInsertNProperNounsUseBufferNForPnonCases() {
    AnalysisTester t = getTester(
        "Kocaeli [P:Noun, Prop; A:NounConsInsert_n]",
        "Boğaziçi [P:Noun, Prop; A:NounConsInsert_n]",
        "Eminönü [P:Noun, Prop; A:NounConsInsert_n]");

    t.expectSingle("kocaeli", matchesTailLex("Noun + A3sg"));
    t.expectAny("kocaelinde", matchesTailLex("Noun + A3sg + Loc"));
    t.expectAny("kocaelinden", matchesTailLex("Noun + A3sg + Abl"));
    t.expectAny("kocaelini", matchesTailLex("Noun + A3sg + Acc"));
    t.expectAny("kocaelince", matchesTailLex("Noun + A3sg + Equ"));
    t.expectAny("kocaelinin", matchesTailLex("Noun + A3sg + Gen"));
    t.expectAny("kocaeliyle", matchesTailLex("Noun + A3sg + Ins"));
    t.expectAny("boğaziçine", matchesTailLex("Noun + A3sg + Dat"));
    t.expectAny("eminönünde", matchesTailLex("Noun + A3sg + Loc"));

    // Standard +yA / >dA / >dAn / +yI / >cA must be blocked on bare NounConsInsert_n roots
    t.expectFail("kocaeliye", "kocaelide", "kocaeliden", "kocaeliyi", "kocaelice",
        "boğaziçiye", "eminönüde");

    // Plural and derived stems must still take normal case transitions (not buffer 'n')
    t.expectAny("kocaelilerde", matchesTailLex("Noun + A3pl + Loc"));
    t.expectAny("kocaeliliye", matchesTailLex("Noun + A3sg + With + Adj + Zero + Noun + A3sg + Dat"));
    t.expectAny("kocaelilikte", matchesTailLex("Noun + A3sg + Ness + Noun + A3sg + Loc"));
  }

  @Test
  public void properNounAndAdjectiveCompoundP3sgRootsRejectBareGhostStems() {
    AnalysisTester t = getTester(
        "bal",
        "köpük",
        "balköpüğü [P:Adj; A:CompoundP3sg; Roots:bal-köpük]",
        "beşik",
        "düz",
        "Beşikdüzü [A:CompoundP3sg; Roots:beşik-düz]",
        "göl",
        "baş",
        "Gölbaşı [P:Noun, Prop; A:NounConsInsert_n, CompoundP3sg; Roots:göl-baş]");

    // Truncated dummy compound stems must not parse as standalone bare words
    t.expectFail("balköpük", "beşikdüz", "gölbaş");

    // Full lemmas and valid compound derivations remain valid
    t.expectAny("balköpüğü", matchesTailLex("Adj"));
    t.expectAny("balköpüklü", matchesTailLex("Noun + A3sg + With + Adj"));
    t.expectAny("balköpükleri", matchesTailLex("Noun + A3pl"));
    t.expectAny("beşikdüzü", matchesTailLex("Noun + A3sg"));
    t.expectAny("beşikdüzüne", matchesTailLex("Noun + A3sg + Dat"));
    t.expectAny("beşikdüzlü", matchesTailLex("Noun + A3sg + With + Adj"));
    t.expectAny("gölbaşı", matchesTailLex("Noun + A3sg"));
    t.expectAny("gölbaşında", matchesTailLex("Noun + A3sg + Loc"));
    t.expectAny("gölbaşlı", matchesTailLex("Noun + A3sg + With + Adj"));
  }

}
