package zemberek.morphology.analysis.mwe;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import zemberek.morphology.morphotactics.Morpheme;

/**
 * Stand-off multi-word expression span over
 * {@link zemberek.morphology.analysis.SentenceAnalysis#getWordAnalyses()}.
 *
 * @param id 1-based MWE index within the sentence (matching PARSEME {@code .cupt} numbering)
 * @param type MWE category ({@code COMPOUND}, {@code PROPER}, {@code FIXED}, {@code REDUP},
 *     {@code PRODUCTIVE_M_REDUP}, {@code LVC}, {@code VID})
 * @param lemma canonical dictionary citation form (e.g. {@code "hafta sonu"}, {@code "fön çekmek"})
 * @param tokenIndices sorted 0-based indices into {@code SentenceAnalysis.getWordAnalyses()}
 * @param headTokenIndex 0-based index of the syntactic/inflectional head token
 * @param voiceDerivations productive verbal voice morphemes ({@code Caus}, {@code Pass},
 *     {@code Recip}, {@code Reflex}, {@code Able}) applied after the base verbal root, or empty
 */
public record MweSpan(
    int id,
    MweType type,
    String lemma,
    int[] tokenIndices,
    int headTokenIndex,
    List<Morpheme> voiceDerivations) {

  private static final Comparator<MweSpan> PARSEME_ORDER = Comparator
      .comparingInt(MweSpan::firstTokenIndex)
      .thenComparingInt(s -> -s.tokenCount())
      .thenComparingInt(MweSpan::headTokenIndex);

  public MweSpan {
    if (id < 1) {
      throw new IllegalArgumentException("MweSpan id must be >= 1: " + id);
    }
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(lemma, "lemma");
    Objects.requireNonNull(tokenIndices, "tokenIndices");
    if (tokenIndices.length == 0) {
      throw new IllegalArgumentException("MweSpan tokenIndices must not be empty");
    }
    tokenIndices = tokenIndices.clone();
    voiceDerivations = voiceDerivations == null ? List.of() : List.copyOf(voiceDerivations);
  }

  /** Creates an unnumbered candidate span (ID {@code 1}) prior to sentence-level sorting. */
  public static MweSpan candidate(
      MweType type,
      String lemma,
      int[] tokenIndices,
      int headTokenIndex,
      List<Morpheme> voiceDerivations) {
    return new MweSpan(1, type, lemma, tokenIndices, headTokenIndex, voiceDerivations);
  }

  /**
   * Sorts candidate spans by start index (placing outer spans before nested inner spans per PARSEME
   * convention) and assigns sequential 1-based IDs ({@code 1..K}).
   */
  public static List<MweSpan> sortAndAssignIds(List<MweSpan> candidates) {
    if (candidates == null || candidates.isEmpty()) {
      return List.of();
    }
    var sorted = new ArrayList<>(candidates);
    sorted.sort(PARSEME_ORDER);
    var numbered = new ArrayList<MweSpan>(sorted.size());
    for (int i = 0; i < sorted.size(); i++) {
      var s = sorted.get(i);
      numbered.add(new MweSpan(
          i + 1, s.type, s.lemma, s.tokenIndices, s.headTokenIndex, s.voiceDerivations));
    }
    return List.copyOf(numbered);
  }

  @Override
  public int[] tokenIndices() {
    return tokenIndices.clone();
  }

  public int firstTokenIndex() {
    return tokenIndices[0];
  }

  public int tokenCount() {
    return tokenIndices.length;
  }

  public boolean isContiguous() {
    for (int i = 1; i < tokenIndices.length; i++) {
      if (tokenIndices[i] != tokenIndices[i - 1] + 1) {
        return false;
      }
    }
    return true;
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof MweSpan other
        && id == other.id
        && type == other.type
        && lemma.equals(other.lemma)
        && Arrays.equals(tokenIndices, other.tokenIndices)
        && headTokenIndex == other.headTokenIndex
        && voiceDerivations.equals(other.voiceDerivations);
  }

  @Override
  public int hashCode() {
    int result = Objects.hash(id, type, lemma, headTokenIndex, voiceDerivations);
    return 31 * result + Arrays.hashCode(tokenIndices);
  }

  @Override
  public String toString() {
    var voice = voiceDerivations.isEmpty()
        ? ""
        : ", voice=" + voiceDerivations.stream().map(m -> m.id).toList();
    return "MweSpan[id=%d, type=%s, lemma=\"%s\", tokens=%s, head=%d%s]"
        .formatted(id, type.getStringForm(), lemma, Arrays.toString(tokenIndices), headTokenIndex, voice);
  }
}
