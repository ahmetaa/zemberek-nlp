package zemberek.ner;

import java.util.Objects;

/**
 * Represents a recognized named or structured entity span within a sentence.
 *
 * @param type entity category (e.g. {@code PER}, {@code ORG}, {@code LOC}, {@code EVENT},
 *     {@code PRODUCT}, {@code WORK_OF_ART}, {@code MISC}, {@code DATE}, {@code TIME},
 *     {@code MONEY}, {@code PERCENT}, {@code URL}, {@code EMAIL})
 * @param text surface text of the span in the original sentence
 * @param charStart inclusive start character offset in the original sentence
 * @param charEnd exclusive end character offset in the original sentence
 * @param tokenStart inclusive start token index in the tokenized sentence
 * @param tokenEnd exclusive end token index in the tokenized sentence
 * @param confidence recognition confidence in {@code [0, 1]} (softmax-calibrated for neural spans,
 *     {@code 1.0f} for deterministic structured spans)
 * @param structured {@code true} if detected by {@link StructuredEntityDetector}, {@code false} if
 *     predicted by {@link IdcnnCrfNerModel}
 */
public record EntitySpan(
    String type,
    String text,
    int charStart,
    int charEnd,
    int tokenStart,
    int tokenEnd,
    float confidence,
    boolean structured) {

  public EntitySpan {
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(text, "text");
    if (charStart < 0 || charEnd < charStart) {
      throw new IllegalArgumentException(
          "Invalid char range: [" + charStart + ", " + charEnd + ")");
    }
    if (tokenStart < 0 || tokenEnd <= tokenStart) {
      throw new IllegalArgumentException(
          "Invalid token range: [" + tokenStart + ", " + tokenEnd + ")");
    }
  }

  /** Number of tokens covered by this entity span. */
  public int tokenCount() {
    return tokenEnd - tokenStart;
  }

  /** Returns {@code true} if this span shares at least one token with {@code other}. */
  public boolean overlapsTokens(EntitySpan other) {
    return this.tokenStart < other.tokenEnd && other.tokenStart < this.tokenEnd;
  }

  /** Returns {@code true} if this span shares at least one character offset with {@code other}. */
  public boolean overlapsChars(EntitySpan other) {
    return this.charStart < other.charEnd && other.charStart < this.charEnd;
  }

  @Override
  public String toString() {
    return String.format("[%s %s] (%d..%d, %.3f)", type, text, charStart, charEnd, confidence);
  }
}
