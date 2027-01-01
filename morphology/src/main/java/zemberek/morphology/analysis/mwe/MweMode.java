package zemberek.morphology.analysis.mwe;

/**
 * Output projection mode for Layer-1 contiguous lexical/syntactic MWEs ({@link MweType#REDUP},
 * {@link MweType#PRODUCTIVE_M_REDUP}, {@link MweType#COMPOUND}, {@link MweType#FIXED},
 * {@link MweType#PROPER}).
 *
 * <p>Layer-2 clausal predicates ({@link MweType#LVC}, {@link MweType#VID}) always preserve 1-to-1
 * tokens and emit stand-off {@link MweSpan} records on
 * {@link zemberek.morphology.analysis.SentenceAnalysis#getMweSpans()}.
 */
public enum MweMode {
  /**
   * Default token-preserving mode: keeps {@code SentenceAnalysis.getWordAnalyses()} 1-to-1 with
   * orthographic tokens (required for Universal Dependencies {@code CoNLL-U} and dependency
   * parsing), guides {@code CompoundP3sg} head disambiguation, and records all Layer-1 and Layer-2
   * MWEs in {@code SentenceAnalysis.getMweSpans()}.
   */
  SPAN,

  /**
   * Unit-collapsing convenience mode: merges contiguous Layer-1 MWEs into a single
   * {@code WordAnalysis} / {@code SingleAnalysis} carrying {@link MweType} metadata while also
   * recording Layer-1 and Layer-2 spans in {@code SentenceAnalysis.getMweSpans()}.
   */
  MERGE
}
