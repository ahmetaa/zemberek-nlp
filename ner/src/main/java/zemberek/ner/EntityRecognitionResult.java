package zemberek.ner;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import zemberek.tokenization.Token;

/**
 * Recognition output for a single sentence, containing the original text, tokenization, and
 * recognized {@link EntitySpan}s.
 */
public record EntityRecognitionResult(
    String text,
    List<Token> tokens,
    List<EntitySpan> entities) {

  public EntityRecognitionResult {
    Objects.requireNonNull(text, "text");
    tokens = tokens == null ? List.of() : List.copyOf(tokens);
    entities = entities == null ? List.of() : List.copyOf(entities);
  }

  /** Returns all entities matching the given entity type (case-sensitive). */
  public List<EntitySpan> entitiesOfType(String type) {
    List<EntitySpan> result = new ArrayList<>();
    for (EntitySpan span : entities) {
      if (span.type().equals(type)) {
        result.add(span);
      }
    }
    return result;
  }

  /** Returns only entities predicted by the neural IDCNN-CRF model. */
  public List<EntitySpan> neuralEntities() {
    List<EntitySpan> result = new ArrayList<>();
    for (EntitySpan span : entities) {
      if (!span.structured()) {
        result.add(span);
      }
    }
    return result;
  }

  /** Returns only entities detected by {@link StructuredEntityDetector}. */
  public List<EntitySpan> structuredEntities() {
    List<EntitySpan> result = new ArrayList<>();
    for (EntitySpan span : entities) {
      if (span.structured()) {
        result.add(span);
      }
    }
    return result;
  }

  /**
   * Converts this result into a legacy {@link NerSentence} for backwards compatibility with
   * existing {@link PerceptronNer} consumers.
   */
  public NerSentence toNerSentence() {
    int n = tokens.size();
    String[] types = new String[n];
    NePosition[] positions = new NePosition[n];
    for (int i = 0; i < n; i++) {
      types[i] = NerDataSet.OUT_TOKEN_TYPE;
      positions[i] = NePosition.OUTSIDE;
    }
    for (EntitySpan span : entities) {
      int start = Math.max(0, span.tokenStart());
      int end = Math.min(n, span.tokenEnd());
      if (start >= end) {
        continue;
      }
      if (end - start == 1) {
        types[start] = span.type();
        positions[start] = NePosition.UNIT;
      } else {
        for (int i = start; i < end; i++) {
          types[i] = span.type();
          if (i == start) {
            positions[i] = NePosition.BEGIN;
          } else if (i == end - 1) {
            positions[i] = NePosition.LAST;
          } else {
            positions[i] = NePosition.INSIDE;
          }
        }
      }
    }
    List<NerToken> nerTokens = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      Token tok = tokens.get(i);
      nerTokens.add(
          new NerToken(
              i, tok.content, NerDataSet.normalizeForNer(tok.content), types[i], positions[i]));
    }
    return new NerSentence(text, nerTokens);
  }
}
