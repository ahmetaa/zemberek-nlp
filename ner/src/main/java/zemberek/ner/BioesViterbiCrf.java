package zemberek.ner;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import zemberek.tokenization.Token;

/**
 * Linear-chain Conditional Random Field (CRF) Viterbi decoder supporting both {@code BIOES}
 * ({@code O}, {@code B-X}, {@code I-X}, {@code E-X}, {@code S-X}) and {@code BIO} ({@code O},
 * {@code B-X}, {@code I-X}) tagging schemes with exact structural validity enforcement.
 *
 * <p>All decoding hot paths operate on caller-supplied scratch arrays to remain allocation-free and
 * thread-safe.
 */
public final class BioesViterbiCrf {

  private final String[] idToTag;
  private final int numTags;
  private final char[] prefixes;   // 'O', 'B', 'I', 'E', 'S'
  private final String[] types;    // "" for 'O', else entity type e.g. "PER"
  private final boolean bioesMode;

  private final float[] transitions;      // raw [prev * numTags + curr]
  private final float[] startTransitions; // raw [tag]
  private final float[] endTransitions;   // raw [tag]

  private final float[] effTransitions;   // masked with -INF for invalid transitions
  private final float[] effStart;         // masked with -INF for invalid start tags
  private final float[] effEnd;           // masked with -INF for invalid end tags

  public BioesViterbiCrf(
      String[] idToTag,
      float[] transitions,
      float[] startTransitions,
      float[] endTransitions) {
    this.idToTag = idToTag.clone();
    this.numTags = idToTag.length;
    if (numTags == 0) {
      throw new IllegalArgumentException("Tag vocabulary cannot be empty");
    }
    if (transitions.length != numTags * numTags) {
      throw new IllegalArgumentException(
          "Expected " + (numTags * numTags) + " transition weights, got " + transitions.length);
    }
    if (startTransitions.length != numTags || endTransitions.length != numTags) {
      throw new IllegalArgumentException("Start/end transition arrays must match numTags");
    }

    this.transitions = transitions.clone();
    this.startTransitions = startTransitions.clone();
    this.endTransitions = endTransitions.clone();

    this.prefixes = new char[numTags];
    this.types = new String[numTags];
    boolean hasEndOrSingle = false;
    for (int i = 0; i < numTags; i++) {
      String tag = idToTag[i];
      if (tag == null || tag.equals("O") || tag.length() < 3 || tag.charAt(1) != '-') {
        prefixes[i] = 'O';
        types[i] = "";
      } else {
        char p = Character.toUpperCase(tag.charAt(0));
        if (p == 'U') {
          p = 'S';
        } else if (p == 'L') {
          p = 'E';
        }
        prefixes[i] = p;
        types[i] = tag.substring(2);
        if (p == 'E' || p == 'S') {
          hasEndOrSingle = true;
        }
      }
    }
    this.bioesMode = hasEndOrSingle;

    this.effStart = new float[numTags];
    this.effEnd = new float[numTags];
    this.effTransitions = new float[numTags * numTags];

    for (int i = 0; i < numTags; i++) {
      effStart[i] = isValidStart(i) ? startTransitions[i] : Float.NEGATIVE_INFINITY;
      effEnd[i] = isValidEnd(i) ? endTransitions[i] : Float.NEGATIVE_INFINITY;
      for (int j = 0; j < numTags; j++) {
        effTransitions[i * numTags + j] =
            isValidTransition(i, j) ? transitions[i * numTags + j] : Float.NEGATIVE_INFINITY;
      }
    }
  }

  public int numTags() {
    return numTags;
  }

  public String[] getIdToTag() {
    return idToTag.clone();
  }

  public String tagName(int id) {
    return idToTag[id];
  }

  public boolean isBioesMode() {
    return bioesMode;
  }

  public float[] getTransitions() {
    return transitions.clone();
  }

  public float[] getStartTransitions() {
    return startTransitions.clone();
  }

  public float[] getEndTransitions() {
    return endTransitions.clone();
  }

  public boolean isValidStart(int tag) {
    char p = prefixes[tag];
    if (bioesMode) {
      return p == 'O' || p == 'B' || p == 'S';
    }
    return p == 'O' || p == 'B';
  }

  public boolean isValidEnd(int tag) {
    if (bioesMode) {
      char p = prefixes[tag];
      return p == 'O' || p == 'E' || p == 'S';
    }
    return true;
  }

  public boolean isValidTransition(int prev, int curr) {
    char p1 = prefixes[prev];
    char p2 = prefixes[curr];
    if (bioesMode) {
      if (p1 == 'O' || p1 == 'E' || p1 == 'S') {
        return p2 == 'O' || p2 == 'B' || p2 == 'S';
      }
      if (p1 == 'B' || p1 == 'I') {
        return (p2 == 'I' || p2 == 'E') && types[prev].equals(types[curr]);
      }
      return false;
    } else {
      if (p1 == 'O') {
        return p2 == 'O' || p2 == 'B';
      }
      if (p1 == 'B' || p1 == 'I') {
        return p2 == 'O' || p2 == 'B' || (p2 == 'I' && types[prev].equals(types[curr]));
      }
      return false;
    }
  }

  /**
   * Decodes the highest-scoring valid tag sequence for {@code emissions[t * numTags + tag]}.
   *
   * @param emissions flattened emission scores of length {@code >= seqLen * numTags}
   * @param seqLen number of tokens in the sentence
   * @param outTags output array of length {@code >= seqLen} receiving decoded tag IDs
   * @param dpPrev scratch array of length {@code >= numTags}
   * @param dpCurr scratch array of length {@code >= numTags}
   * @param backptr scratch array of length {@code >= seqLen * numTags}
   * @return exact Viterbi sequence score
   */
  public float decode(
      float[] emissions,
      int seqLen,
      int[] outTags,
      float[] dpPrev,
      float[] dpCurr,
      int[] backptr) {
    if (seqLen <= 0) {
      return 0f;
    }
    int k = numTags;

    // t = 0
    for (int c = 0; c < k; c++) {
      dpPrev[c] = effStart[c] + emissions[c];
      backptr[c] = -1;
    }

    // t = 1 .. seqLen - 1
    for (int t = 1; t < seqLen; t++) {
      int emitOff = t * k;
      int bpOff = t * k;
      for (int c = 0; c < k; c++) {
        float bestVal = Float.NEGATIVE_INFINITY;
        int bestPrev = 0;
        for (int p = 0; p < k; p++) {
          float prevScore = dpPrev[p];
          if (prevScore == Float.NEGATIVE_INFINITY) {
            continue;
          }
          float trans = effTransitions[p * k + c];
          if (trans == Float.NEGATIVE_INFINITY) {
            continue;
          }
          float cand = prevScore + trans;
          if (cand > bestVal) {
            bestVal = cand;
            bestPrev = p;
          }
        }
        dpCurr[c] = bestVal + emissions[emitOff + c];
        backptr[bpOff + c] = bestPrev;
      }
      System.arraycopy(dpCurr, 0, dpPrev, 0, k);
    }

    // Termination
    float bestFinal = Float.NEGATIVE_INFINITY;
    int bestLast = 0;
    for (int c = 0; c < k; c++) {
      float score = dpPrev[c] + effEnd[c];
      if (score > bestFinal) {
        bestFinal = score;
        bestLast = c;
      }
    }

    // Fallback if an unusual tagset had no valid end state (should never happen when 'O' exists)
    if (bestFinal == Float.NEGATIVE_INFINITY) {
      for (int c = 0; c < k; c++) {
        if (dpPrev[c] > bestFinal) {
          bestFinal = dpPrev[c];
          bestLast = c;
        }
      }
    }

    // Backtrack
    int curr = bestLast;
    for (int t = seqLen - 1; t >= 0; t--) {
      outTags[t] = curr;
      curr = backptr[t * k + curr];
      if (curr < 0 && t > 0) {
        curr = 0;
      }
    }
    return bestFinal;
  }

  /** Convenience overload allocating temporary scratch buffers (for tests or one-off calls). */
  public int[] decode(float[] emissions, int seqLen) {
    int[] out = new int[seqLen];
    if (seqLen == 0) {
      return out;
    }
    decode(
        emissions,
        seqLen,
        out,
        new float[numTags],
        new float[numTags],
        new int[seqLen * numTags]);
    return out;
  }

  /**
   * Converts a decoded tag sequence and emission matrix into typed {@link EntitySpan}s with
   * softmax-calibrated span confidence scores.
   */
  public List<EntitySpan> extractSpans(
      String sentenceText, List<Token> tokens, int[] tagIds, float[] emissions) {
    int n = tokens.size();
    if (n == 0) {
      return List.of();
    }

    List<EntitySpan> spans = new ArrayList<>();
    int openStart = -1;
    String openType = null;

    for (int i = 0; i < n; i++) {
      int tagId = tagIds[i];
      char p = prefixes[tagId];
      String type = types[tagId];

      if (p == 'S') {
        if (openStart >= 0) {
          spans.add(makeSpan(sentenceText, tokens, tagIds, emissions, openType, openStart, i));
          openStart = -1;
          openType = null;
        }
        spans.add(makeSpan(sentenceText, tokens, tagIds, emissions, type, i, i + 1));
      } else if (p == 'B') {
        if (openStart >= 0) {
          spans.add(makeSpan(sentenceText, tokens, tagIds, emissions, openType, openStart, i));
        }
        openStart = i;
        openType = type;
      } else if (p == 'I') {
        if (openStart < 0 || !type.equals(openType)) {
          if (openStart >= 0) {
            spans.add(makeSpan(sentenceText, tokens, tagIds, emissions, openType, openStart, i));
          }
          openStart = i;
          openType = type;
        }
      } else if (p == 'E') {
        if (openStart >= 0 && type.equals(openType)) {
          spans.add(makeSpan(sentenceText, tokens, tagIds, emissions, openType, openStart, i + 1));
        } else {
          if (openStart >= 0) {
            spans.add(makeSpan(sentenceText, tokens, tagIds, emissions, openType, openStart, i));
          }
          spans.add(makeSpan(sentenceText, tokens, tagIds, emissions, type, i, i + 1));
        }
        openStart = -1;
        openType = null;
      } else { // 'O'
        if (openStart >= 0) {
          spans.add(makeSpan(sentenceText, tokens, tagIds, emissions, openType, openStart, i));
          openStart = -1;
          openType = null;
        }
      }
    }

    if (openStart >= 0) {
      spans.add(makeSpan(sentenceText, tokens, tagIds, emissions, openType, openStart, n));
    }
    return spans;
  }

  private EntitySpan makeSpan(
      String sentenceText,
      List<Token> tokens,
      int[] tagIds,
      float[] emissions,
      String type,
      int tokenStart,
      int tokenEnd) {
    Token first = tokens.get(tokenStart);
    Token last = tokens.get(tokenEnd - 1);
    int charStart = Math.max(0, first.start);
    int charEnd = last.end + 1;
    String spanText;
    if (sentenceText != null && charStart <= charEnd && charEnd <= sentenceText.length()) {
      spanText = sentenceText.substring(charStart, charEnd);
    } else {
      StringBuilder sb = new StringBuilder();
      for (int i = tokenStart; i < tokenEnd; i++) {
        if (i > tokenStart) {
          sb.append(' ');
        }
        sb.append(tokens.get(i).content);
      }
      spanText = sb.toString();
      charEnd = charStart + spanText.length();
    }

    float confidence = computeSpanConfidence(tagIds, emissions, tokenStart, tokenEnd);
    return new EntitySpan(type, spanText, charStart, charEnd, tokenStart, tokenEnd, confidence, false);
  }

  /**
   * Geometric mean of per-token emission softmax probabilities across {@code [tokenStart, tokenEnd)}.
   */
  private float computeSpanConfidence(
      int[] tagIds, float[] emissions, int tokenStart, int tokenEnd) {
    if (emissions == null || emissions.length < tokenEnd * numTags) {
      return 1.0f;
    }
    double sumLogProb = 0.0;
    int k = numTags;
    for (int t = tokenStart; t < tokenEnd; t++) {
      int off = t * k;
      float maxVal = Float.NEGATIVE_INFINITY;
      for (int c = 0; c < k; c++) {
        float v = emissions[off + c];
        if (v > maxVal) {
          maxVal = v;
        }
      }
      double sumExp = 0.0;
      for (int c = 0; c < k; c++) {
        sumExp += Math.exp(emissions[off + c] - maxVal);
      }
      double logZ = maxVal + Math.log(sumExp);
      sumLogProb += emissions[off + tagIds[t]] - logZ;
    }
    double avgLogProb = sumLogProb / (tokenEnd - tokenStart);
    float conf = (float) Math.exp(avgLogProb);
    if (Float.isNaN(conf) || conf < 0f) {
      return 0f;
    }
    return Math.min(1.0f, conf);
  }

  /** Returns the score of a specific tag sequence under the raw CRF parameters (for testing). */
  public float scoreSequence(float[] emissions, int[] tags) {
    int n = tags.length;
    if (n == 0) {
      return 0f;
    }
    float score = effStart[tags[0]] + emissions[tags[0]];
    for (int t = 1; t < n; t++) {
      score += effTransitions[tags[t - 1] * numTags + tags[t]] + emissions[t * numTags + tags[t]];
    }
    score += effEnd[tags[n - 1]];
    return score;
  }

  @Override
  public String toString() {
    return "BioesViterbiCrf{numTags=" + numTags + ", bioesMode=" + bioesMode
        + ", tags=" + Arrays.toString(idToTag) + "}";
  }
}
