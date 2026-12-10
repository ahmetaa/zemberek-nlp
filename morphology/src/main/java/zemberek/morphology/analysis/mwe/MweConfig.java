package zemberek.morphology.analysis.mwe;

import java.util.Objects;

/**
 * Immutable configuration for Multi-Word Expression (MWE) recognition in
 * {@link zemberek.morphology.TurkishMorphology}.
 *
 * <p>Passing an {@code MweConfig} to {@code TurkishMorphology.Builder.enableMultiWordExpressions}
 * activates MWE analysis; leaving it unset keeps MWE dictionaries unloaded and zero-cost.
 */
public final class MweConfig {

  private static final MweConfig DEFAULT = builder().build();

  private final MweMode mode;
  private final MultiWordExpressionLexicon mweLexicon;
  private final boolean enableProductiveMReduplication;

  private MweConfig(Builder builder) {
    this.mode = Objects.requireNonNull(builder.mode, "mode");
    this.mweLexicon = builder.mweLexicon;
    this.enableProductiveMReduplication = builder.enableProductiveMReduplication;
  }

  /** Default configuration: {@link MweMode#SPAN}, default {@code tr/mwe.dict}, and {@code m}-reduplication enabled. */
  public static MweConfig defaults() {
    return DEFAULT;
  }

  /** Configuration with the given {@link MweMode} and default dictionaries/rules. */
  public static MweConfig ofMode(MweMode mode) {
    return mode == MweMode.SPAN ? DEFAULT : builder().mode(mode).build();
  }

  public static Builder builder() {
    return new Builder();
  }

  public MweMode mode() {
    return mode;
  }

  /** Custom Layer-1 lexicon, or {@code null} to load {@link MultiWordExpressionLexicon#getDefault()}. */
  public MultiWordExpressionLexicon mweLexicon() {
    return mweLexicon;
  }

  public boolean enableProductiveMReduplication() {
    return enableProductiveMReduplication;
  }

  public static final class Builder {
    private MweMode mode = MweMode.SPAN;
    private MultiWordExpressionLexicon mweLexicon;
    private boolean enableProductiveMReduplication = true;

    private Builder() {}

    public Builder mode(MweMode mode) {
      this.mode = Objects.requireNonNull(mode, "mode");
      return this;
    }

    public Builder mweLexicon(MultiWordExpressionLexicon mweLexicon) {
      this.mweLexicon = mweLexicon;
      return this;
    }

    public Builder enableProductiveMReduplication(boolean enable) {
      this.enableProductiveMReduplication = enable;
      return this;
    }

    public MweConfig build() {
      return new MweConfig(this);
    }
  }
}
