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
}
