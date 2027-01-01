package zemberek.morphology.analysis.mwe;

import java.util.List;
import java.util.Objects;
import zemberek.core.turkish.PrimaryPos;
import zemberek.core.turkish.RootAttribute;
import zemberek.core.turkish.SecondaryPos;
import zemberek.morphology.lexicon.DictionaryItem;

/**
 * Immutable multi-word expression (MWE) entry.
 *
 * <p>In Turkish, inflection attaches to the rightmost (head) word while preceding words remain
 * fixed. Each entry pairs the canonical multi-word {@link DictionaryItem} ({@link #fullItem})
 * exposed in {@link zemberek.morphology.analysis.SingleAnalysis} with an internal head-word
 * {@link DictionaryItem} ({@link #headItem}) used for suffix analysis.
 */
public record MultiWordExpression(
    String lemma,
    List<String> prefixTokens,
    String normalizedPrefix,
    String headRoot,
    MweType type,
    DictionaryItem fullItem,
    DictionaryItem headItem) {

  public MultiWordExpression {
    Objects.requireNonNull(lemma, "lemma");
    prefixTokens = List.copyOf(Objects.requireNonNull(prefixTokens, "prefixTokens"));
    if (prefixTokens.isEmpty()) {
      throw new IllegalArgumentException("MWE requires at least one prefix token: " + lemma);
    }
    Objects.requireNonNull(normalizedPrefix, "normalizedPrefix");
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(fullItem, "fullItem");
    Objects.requireNonNull(headItem, "headItem");
  }

  public int tokenCount() {
    return prefixTokens.size() + 1;
  }

  public PrimaryPos primaryPos() {
    return fullItem.primaryPos;
  }

  public SecondaryPos secondaryPos() {
    return fullItem.secondaryPos;
  }

  public boolean hasCompoundP3sg() {
    return fullItem.hasAttribute(RootAttribute.CompoundP3sg)
        && headRoot != null
        && !headRoot.isEmpty();
  }

  @Override
  public String toString() {
    var pos = secondaryPos() == SecondaryPos.None
        ? primaryPos().shortForm
        : primaryPos().shortForm + "," + secondaryPos().shortForm;
    return "%s [%s; Mwe:%s]".formatted(lemma, pos, type.getStringForm());
  }
}
