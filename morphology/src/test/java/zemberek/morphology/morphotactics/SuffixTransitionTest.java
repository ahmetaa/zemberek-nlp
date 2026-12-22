package zemberek.morphology.morphotactics;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import org.junit.Test;
import zemberek.morphology.analysis.SearchPath;

public class SuffixTransitionTest {

  private static SuffixTransition transition(String from, String to, String tpl, Condition cond) {
    return new SuffixTransition.Builder()
        .from(MorphemeState.nonTerminal(from, TurkishMorphotactics.noun))
        .to(MorphemeState.nonTerminal(to, TurkishMorphotactics.noun))
        .surfaceTemplate(tpl).setCondition(cond).build();
  }

  private static Condition countingCondition(String label, int[] calls) {
    return new AbstractCondition() {
      @Override public boolean accept(SearchPath path) { return true; }
      @Override public String toString() { calls[0]++; return label; }
    };
  }

  @Test
  public void equalsContractAndShortCircuit() {
    int[] calls = {0};
    Condition shared = countingCondition("c1", calls);
    SuffixTransition t1 = transition("A", "B", "", shared);
    SuffixTransition t2 = transition("A", "B", "", shared);
    SuffixTransition noCond = transition("A", "B", "", null);

    assertEquals(t1, t1);
    assertEquals(t1, t2);
    assertEquals(t2, t1);
    assertEquals(noCond, transition("A", "B", "", null));
    assertNotEquals(t1, noCond);
    assertNotEquals(noCond, t1);
    assertNotEquals(t1, null);
    assertNotEquals(t1, "other");

    SuffixTransition base = transition("A", "B", "lAr", countingCondition("x", calls));
    assertNotEquals(base, transition("A", "B", "dAn", countingCondition("y", calls)));
    assertNotEquals(base, transition("C", "B", "lAr", countingCondition("y", calls)));
    assertNotEquals(base, transition("A", "C", "lAr", countingCondition("y", calls)));
    assertEquals(0, calls[0]); // Short-circuit paths must not call Condition.toString().

    SuffixTransition sameText = transition("A", "B", "", countingCondition("c1", calls));
    assertEquals(t1, sameText);
    assertEquals(sameText, t1);
    assertEquals(t1.hashCode(), sameText.hashCode());
    assertNotEquals(t1, transition("A", "B", "", countingCondition("c2", calls)));
  }
}
