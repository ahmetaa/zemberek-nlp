package zemberek.ner;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.Test;
import zemberek.tokenization.Token;
import zemberek.tokenization.TurkishTokenizer;

public class BioesViterbiCrfTest {

  private static final String[] BIOES_TAGS = {
      "O",
      "B-PER", "I-PER", "E-PER", "S-PER",
      "B-ORG", "I-ORG", "E-ORG", "S-ORG"
  };

  private static final String[] BIO_TAGS = {
      "O", "B-PER", "I-PER", "B-LOC", "I-LOC"
  };

  @Test
  public void viterbiMatchesBruteForceBioes() {
    Random rng = new Random(42);
    int k = BIOES_TAGS.length;
    float[] trans = randomArray(rng, k * k, -1f, 1f);
    float[] start = randomArray(rng, k, -1f, 1f);
    float[] end = randomArray(rng, k, -1f, 1f);
    BioesViterbiCrf crf = new BioesViterbiCrf(BIOES_TAGS, trans, start, end);
    assertTrue(crf.isBioesMode());

    for (int seqLen = 1; seqLen <= 5; seqLen++) {
      float[] emissions = randomArray(rng, seqLen * k, -2f, 2f);
      int[] decoded = crf.decode(emissions, seqLen);
      float decodedScore = crf.scoreSequence(emissions, decoded);

      // Brute-force enumerate all k^seqLen sequences
      int[] bestSeq = new int[seqLen];
      float bestScore = Float.NEGATIVE_INFINITY;
      int[] cur = new int[seqLen];
      int total = 1;
      for (int i = 0; i < seqLen; i++) {
        total *= k;
      }
      for (int mask = 0; mask < total; mask++) {
        int m = mask;
        for (int t = seqLen - 1; t >= 0; t--) {
          cur[t] = m % k;
          m /= k;
        }
        float s = crf.scoreSequence(emissions, cur);
        if (s > bestScore) {
          bestScore = s;
          System.arraycopy(cur, 0, bestSeq, 0, seqLen);
        }
      }

      assertEquals("Score mismatch for len=" + seqLen, bestScore, decodedScore, 1e-4f);
      assertTrue(
          "Path mismatch for len=" + seqLen + ": expected " + Arrays.toString(bestSeq)
              + " got " + Arrays.toString(decoded),
          Arrays.equals(bestSeq, decoded));
    }
  }

  @Test
  public void viterbiMatchesBruteForceBio() {
    Random rng = new Random(99);
    int k = BIO_TAGS.length;
    BioesViterbiCrf crf = new BioesViterbiCrf(
        BIO_TAGS,
        randomArray(rng, k * k, -1f, 1f),
        randomArray(rng, k, -1f, 1f),
        randomArray(rng, k, -1f, 1f));
    assertFalse(crf.isBioesMode());

    int seqLen = 5;
    float[] emissions = randomArray(rng, seqLen * k, -2f, 2f);
    int[] decoded = crf.decode(emissions, seqLen);
    float decodedScore = crf.scoreSequence(emissions, decoded);

    float bestScore = Float.NEGATIVE_INFINITY;
    int[] cur = new int[seqLen];
    int total = (int) Math.pow(k, seqLen);
    for (int mask = 0; mask < total; mask++) {
      int m = mask;
      for (int t = seqLen - 1; t >= 0; t--) {
        cur[t] = m % k;
        m /= k;
      }
      float s = crf.scoreSequence(emissions, cur);
      if (s > bestScore) {
        bestScore = s;
      }
    }
    assertEquals(bestScore, decodedScore, 1e-4f);
  }

  @Test
  public void blocksInvalidBioesTransitionsAndExtractsSpans() {
    int k = BIOES_TAGS.length;
    BioesViterbiCrf crf = new BioesViterbiCrf(
        BIOES_TAGS, new float[k * k], new float[k], new float[k]);

    // Try to force invalid sequence: I-PER -> E-ORG -> B-PER (at end)
    // Also strongly penalize B-ORG at t=0 so B-ORG -> E-ORG cannot rescue E-ORG.
    float[] emissions = new float[3 * k];
    emissions[0 * k + 2] = 100f;  // I-PER at t=0 (invalid start!)
    emissions[0 * k + 1] = 5f;    // B-PER at t=0 (valid)
    emissions[0 * k + 5] = -200f; // B-ORG at t=0 (ruled out)
    emissions[1 * k + 7] = 100f;  // E-ORG at t=1 (cannot follow B-PER!)
    emissions[1 * k + 3] = 5f;    // E-PER at t=1 (valid)
    emissions[2 * k + 1] = 100f;  // B-PER at t=2 (invalid end!)
    emissions[2 * k + 8] = 5f;    // S-ORG at t=2 (valid)

    int[] tags = crf.decode(emissions, 3);
    assertEquals("B-PER", crf.tagName(tags[0]));
    assertEquals("E-PER", crf.tagName(tags[1]));
    assertEquals("S-ORG", crf.tagName(tags[2]));

    String text = "Cahit Arf ODTÜ";
    List<Token> tokens = TurkishTokenizer.DEFAULT.tokenize(text);
    List<EntitySpan> spans = crf.extractSpans(text, tokens, tags, emissions);
    assertEquals(2, spans.size());

    EntitySpan s0 = spans.get(0);
    assertEquals("PER", s0.type());
    assertEquals("Cahit Arf", s0.text());
    assertEquals(0, s0.charStart());
    assertEquals(9, s0.charEnd());
    assertEquals(0, s0.tokenStart());
    assertEquals(2, s0.tokenEnd());
    assertTrue(s0.confidence() >= 0f && s0.confidence() <= 1f);

    EntitySpan s1 = spans.get(1);
    assertEquals("ORG", s1.type());
    assertEquals("ODTÜ", s1.text());
    assertEquals(10, s1.charStart());
    assertEquals(14, s1.charEnd());
  }

  private static float[] randomArray(Random rng, int len, float min, float max) {
    float[] arr = new float[len];
    for (int i = 0; i < len; i++) {
      arr[i] = min + rng.nextFloat() * (max - min);
    }
    return arr;
  }
}
