package zemberek.morphology.analysis.mwe;

import zemberek.core.enums.StringEnum;
import zemberek.core.enums.StringEnumMap;

/**
 * Semantic and morphosyntactic classification for Turkish multi-word expressions (MWEs).
 */
public enum MweType implements StringEnum {
  /** Lexicalized or cranberry reduplication where non-head tokens are frozen (e.g. {@code abur cubur}, {@code apar topar}). */
  REDUP("Redup"),

  /** Productive phonological {@code m}-reduplication echoing the first word (e.g. {@code kitap mitap}, {@code ekmek mekmekten}). */
  PRODUCTIVE_M_REDUP("MRedup"),

  /** Contiguous nominal or verb-derived lexical compound inflecting at the head (e.g. {@code hafta sonu}, {@code kod adı}). */
  COMPOUND("Compound"),

  /** Invariant multi-word function construct, conjunction, determiner, or postposition (e.g. {@code ya da}, {@code yanı sıra}). */
  FIXED("Fixed"),

  /** Multi-word proper noun, institution, place name, or technical eponym (e.g. {@code Resmî Gazete}, {@code Runge Kutta}). */
  PROPER("Proper"),

  /** Clausal light-verb construction pairing a nominal complement with a light verb (e.g. {@code yardım etmek}, {@code fön çekmek}). */
  LVC("LVC"),

  /** Clausal verbal idiom with non-compositional semantics and fixed case slots (e.g. {@code sona ermek}, {@code ok yaydan çıkmak}). */
  VID("VID");

  private static final StringEnumMap<MweType> MAP = StringEnumMap.get(MweType.class);

  private final String form;

  MweType(String form) {
    this.form = form;
  }

  @Override
  public String getStringForm() {
    return form;
  }

  /**
   * Returns {@code true} for Layer-2 clausal/verbal predicate MWEs ({@link #LVC}, {@link #VID}),
   * which are always represented as stand-off {@link MweSpan}s rather than merged single tokens.
   */
  public boolean isVerbalPredicate() {
    return this == LVC || this == VID;
  }

  public static MweType fromString(String s) {
    return MAP.getEnum(s);
  }
}
