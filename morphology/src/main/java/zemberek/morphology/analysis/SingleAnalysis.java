package zemberek.morphology.analysis;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import zemberek.core.turkish.PrimaryPos;
import zemberek.core.turkish.RootAttribute;
import zemberek.core.turkish.StemAndEnding;
import zemberek.morphology.analysis.mwe.MweType;
import zemberek.morphology.lexicon.DictionaryItem;
import zemberek.morphology.morphotactics.Morpheme;
import zemberek.morphology.morphotactics.TurkishMorphotactics;

/**
 * This class represents a single morphological analysis result.
 */
public class SingleAnalysis {

  // Dictionary Item of the analysis.
  private final DictionaryItem item;

  // Contains Morphemes and their surface form (actual appearance in the normalized input)
  // List also contain the root (unchanged or modified) of the Dictionary item.
  // For example, for normalized input "kedilere"
  // This list may contain "kedi:Noun, ler:A3pl , e:Dat" information.
  private final List<MorphemeData> morphemeDataList;

  // groupBoundaries holds the index values of morphemes.
  private final int[] groupBoundaries;

  // Non-null when this analysis represents a merged multi-word expression (Layer 1).
  private final MweType mweType;

  // cached hash value.
  private final int hash;

  public SingleAnalysis(
      DictionaryItem item,
      List<MorphemeData> morphemeDataList,
      int[] groupBoundaries) {
    this(item, morphemeDataList, groupBoundaries, null);
  }

  public SingleAnalysis(
      DictionaryItem item,
      List<MorphemeData> morphemeDataList,
      int[] groupBoundaries,
      MweType mweType) {
    this.item = item;
    this.morphemeDataList = morphemeDataList;
    this.groupBoundaries = groupBoundaries;
    this.mweType = mweType;
    int baseHash = 31 * item.hashCode() + morphemeDataList.hashCode();
    this.hash = mweType == null ? baseHash : 31 * baseHash + mweType.hashCode();
  }

  /**
   * Returns the {@link MweType} when this analysis represents a merged Layer-1 Multi-Word
   * Expression, or {@code null} for ordinary single-word analyses.
   */
  public MweType getMweType() {
    return mweType;
  }

  public boolean isMwe() {
    return mweType != null;
  }

  public static SingleAnalysis unknown(String input) {
    DictionaryItem item = DictionaryItem.UNKNOWN;
    MorphemeData s = new MorphemeData(Morpheme.UNKNOWN, input);
    int[] boundaries = {0};
    return new SingleAnalysis(item, Collections.singletonList(s), boundaries);
  }

  public static SingleAnalysis dummy(String input, DictionaryItem item) {
    MorphemeData s = new MorphemeData(Morpheme.UNKNOWN, input);
    int[] boundaries = {0};
    return new SingleAnalysis(item, Collections.singletonList(s), boundaries);
  }

  public String surfaceForm() {
    String ending = getEnding();
    return ending.isEmpty() ? getStem() : getStem() + ending;
  }

  public static class MorphemeGroup {

    List<MorphemeData> morphemes;

    public MorphemeGroup(List<MorphemeData> morphemes) {
      this.morphemes = morphemes;
    }

    public List<MorphemeData> getMorphemes() {
      return morphemes;
    }

    public PrimaryPos getPos() {
      for (MorphemeData mSurface : morphemes) {
        if (mSurface.morpheme.pos != null && mSurface.morpheme.pos != PrimaryPos.Unknown) {
          return mSurface.morpheme.pos;
        }
      }
      return PrimaryPos.Unknown;
    }

    public String surfaceForm() {
      StringBuilder sb = new StringBuilder();
      for (MorphemeData mSurface : morphemes) {
        sb.append(mSurface.surface);
      }
      return sb.toString();
    }

    public String surfaceFormSkipPosRoot() {
      StringBuilder sb = new StringBuilder();
      for (MorphemeData mSurface : morphemes) {
        if (mSurface.morpheme.pos != null) {
          continue;
        }
        sb.append(mSurface.surface);
      }
      return sb.toString();
    }

    public String lexicalForm() {
      StringBuilder sb = new StringBuilder();
      for (MorphemeData mSurface : morphemes) {
        sb.append(mSurface.morpheme.id);
      }
      return sb.toString();
    }

  }

  public boolean containsInformalMorpheme() {
    for (MorphemeData data : morphemeDataList) {
      if (data.morpheme.informal) {
        return true;
      }
    }
    return false;
  }

  int getMorphemeGroupCount() {
    return groupBoundaries.length;
  }

  /**
   * Returns the concatenated suffix surfaces.
   * <pre>
   *   "elmalar"      -> "lar"
   *   "elmalara"     -> "lara"
   *   "okutturdular" -> "tturdular"
   *   "arıyor"       -> "ıyor"
   * </pre>
   *
   * @return concatenated suffix surfaces.
   */
  public boolean hasEnding() {
    for (int i = 1; i < morphemeDataList.size(); i++) {
      if (!morphemeDataList.get(i).surface.isEmpty()) {
        return true;
      }
    }
    return false;
  }

  public String getEnding() {
    String single = null;
    StringBuilder sb = null;
    // skip the root.
    for (int i = 1; i < morphemeDataList.size(); i++) {
      String surface = morphemeDataList.get(i).surface;
      if (surface.isEmpty()) {
        continue;
      }
      if (sb != null) {
        sb.append(surface);
      } else if (single == null) {
        single = surface;
      } else {
        sb = new StringBuilder(single.length() + surface.length() + 4);
        sb.append(single).append(surface);
      }
    }
    if (sb != null) {
      return sb.toString();
    }
    return single != null ? single : "";
  }

  /**
   * Returns the stem of the word. Stem may be different than the lemma of the word.
   * <pre>
   *   "elmalar"      -> "elma"
   *   "kitabımız"    -> "kitab"
   *   "okutturdular" -> "oku"
   *   "arıyor"       -> "ar"
   * </pre>
   * TODO: decide for inputs like "12'ye and "Ankara'da"
   *
   * @return concatenated suffix surfaces.
   */
  public String getStem() {
    return morphemeDataList.get(0).surface;
  }

  public boolean containsMorpheme(Morpheme morpheme) {
    for (MorphemeData morphemeData : morphemeDataList) {
      if (morphemeData.morpheme == morpheme) {
        return true;
      }
    }
    return false;
  }

  /**
   * Splits the parse into stem and ending. Such as:
   * <pre>
   * "kitaplar" -> "kitap-lar"
   * "kitabımdaki" -> "kitab-ımdaki"
   * "kitap" -> "kitap-"
   * </pre>
   *
   * @return a StemAndEnding instance carrying stem and ending. If ending has no surface content
   * empty string is used.
   */
  public StemAndEnding getStemAndEnding() {
    return new StemAndEnding(getStem(), getEnding());
  }


  public DictionaryItem getDictionaryItem() {
    return item;
  }

  public boolean isUnknown() {
    return item.isUnknown();
  }

  public boolean isRuntime() {
    return item.hasAttribute(RootAttribute.Runtime);
  }

  public boolean isKnownLexical() {
    return !isUnknown() && !isRuntime();
  }

  public boolean isRegularWord() {
    return isKnownLexical() && !item.isProperNoun() && !item.isAbbreviation();
  }


  public List<MorphemeData> getMorphemeDataList() {
    return morphemeDataList;
  }

  public List<Morpheme> getMorphemes() {
    List<Morpheme> morphemes = new ArrayList<>(morphemeDataList.size());
    for (MorphemeData data : morphemeDataList) {
      morphemes.add(data.morpheme);
    }
    return morphemes;
  }

  public MorphemeGroup getGroup(int groupIndex) {
    if (groupIndex < 0 || groupIndex >= groupBoundaries.length) {
      throw new IllegalArgumentException("There are only " + groupBoundaries.length +
          " morpheme groups. But input is " + groupIndex);
    }
    int endIndex = groupIndex == groupBoundaries.length - 1 ?
        morphemeDataList.size() : groupBoundaries[groupIndex + 1];

    return new MorphemeGroup(morphemeDataList.subList(groupBoundaries[groupIndex], endIndex));
  }

  // container for Morphemes and their surface forms.
  public static class MorphemeData {

    public final Morpheme morpheme;
    public final String surface;

    public MorphemeData(Morpheme morpheme, String surface) {
      this.morpheme = morpheme;
      this.surface = surface;
    }

    public String toString() {
      return toMorphemeString();
    }

    public String toMorphemeString() {
      return surfaceString() + morpheme.id;
    }

    private String surfaceString() {
      return surface.isEmpty() ? "" : surface + ":";
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (o == null || getClass() != o.getClass()) {
        return false;
      }

      MorphemeData that = (MorphemeData) o;

      if (!morpheme.equals(that.morpheme)) {
        return false;
      }
      return surface.equals(that.surface);
    }

    @Override
    public int hashCode() {
      int result = morpheme.hashCode();
      result = 31 * result + surface.hashCode();
      return result;
    }
  }

  public MorphemeGroup getLastGroup() {
    return getGroup(groupBoundaries.length - 1);
  }

  public MorphemeGroup[] getGroups() {
    MorphemeGroup[] groups = new MorphemeGroup[groupBoundaries.length];
    for (int i = 0; i < groups.length; i++) {
      groups[i] = getGroup(i);
    }
    return groups;
  }


  private static final ConcurrentHashMap<Morpheme, MorphemeData> emptyMorphemeCache =
      new ConcurrentHashMap<>();

  // Here we generate a SingleAnalysis from a search path.
  public static SingleAnalysis fromSearchPath(SearchPath searchPath) {
    int len = searchPath.getLength();
    SearchPath[] chain = new SearchPath[len];
    int idx = len - 1;
    for (SearchPath p = searchPath; p != null; p = p.previous) {
      chain[idx--] = p;
    }

    List<MorphemeData> morphemes = new ArrayList<>(len);
    int derivationCount = 0;

    for (int i = 0; i < len; i++) {
      SearchPath node = chain[i];

      if (node.currentState.derivative) {
        derivationCount++;
      }

      Morpheme morpheme = node.currentState.morpheme;

      // we skip these two morphemes as they create visual noise and does not carry much information.
      if (morpheme == TurkishMorphotactics.nom || morpheme == TurkishMorphotactics.pnon) {
        continue;
      }

      // if empty, use the cache.
      if (node.surface.isEmpty()) {
        morphemes.add(
            emptyMorphemeCache.computeIfAbsent(morpheme, m -> new MorphemeData(m, "")));
        continue;
      }

      morphemes.add(new MorphemeData(morpheme, node.surface));
    }

    int[] groupBoundaries = new int[derivationCount + 1];
    groupBoundaries[0] = 0; // we assume there is always an IG

    int morphemeCounter = 0, derivationCounter = 1;
    for (MorphemeData morphemeData : morphemes) {
      if (morphemeData.morpheme.derivational) {
        groupBoundaries[derivationCounter] = morphemeCounter;
        derivationCounter++;
      }
      morphemeCounter++;
    }

    // if dictionary item is `Dummy`, use the referenced item.
    // `Dummy` items are usually generated for some compound words. For example for `zeytinyağı`
    // a DictionaryItem is generated with root "zeytinyağ". But here we switch to the original.
    DictionaryItem item = searchPath.getDictionaryItem();
    if (item.hasAttribute(RootAttribute.Dummy)) {
      item = item.getReferenceItem();
    }
    return new SingleAnalysis(item, morphemes, groupBoundaries);
  }

  public boolean containsAnyMorpheme(Morpheme... morphemes) {
    for (Morpheme morpheme : morphemes) {
      if (containsMorpheme(morpheme)) {
        return true;
      }
    }
    return false;
  }

  /**
   * This method is used for modifying the dictionary item and stem of an analysis without changing
   * the suffix morphemes. This is used for generating result for inputs like "5'e"
   *
   * @param item new DictionaryItem
   * @param stem new stem
   * @return new SingleAnalysis object with given DictionaryItem and stem.
   */
  public SingleAnalysis copyFor(DictionaryItem item, String stem) {
    return copyFor(item, stem, this.mweType);
  }

  public SingleAnalysis copyFor(DictionaryItem item, String stem, MweType mweType) {
    // copy morpheme-surface list.
    List<MorphemeData> data = new ArrayList<>(morphemeDataList);
    // replace the stem surface. it is in the first morpheme.
    data.set(0, new MorphemeData(data.get(0).morpheme, stem));
    return new SingleAnalysis(item, data, groupBoundaries.clone(), mweType);
  }

  /**
   * Returns surface forms list of all root and derivational roots of a parse. Examples:
   * <pre>
   * "kitaplar"  ->["kitap"]
   * "kitabım"   ->["kitab"]
   * "kitaplaşır"->["kitap", "kitaplaş"]
   * "kavrulduk" ->["kavr","kavrul"]
   * </pre>
   */
  public List<String> getStems() {
    List<String> stems = new ArrayList<>(groupBoundaries.length);
    stems.add(getStem());
    if (groupBoundaries.length > 1) {
      String previousStem = getGroup(0).surfaceForm();
      for (int i = 1; i < groupBoundaries.length; i++) {
        MorphemeGroup ig = getGroup(i);
        MorphemeData suffixData = ig.morphemes.get(0);

        String surface = suffixData.surface;
        String stem = previousStem + surface;
        if (!stems.contains(stem)) {
          stems.add(stem);
        }
        if (i + 1 < groupBoundaries.length) {
          previousStem = previousStem + ig.surfaceForm();
        }
      }
    }
    return stems;
  }


  /**
   * Returns list of all lemmas of a parse. Examples:
   * <pre>
   * "kitaplar"  ->["kitap"]
   * "kitabım"   ->["kitap"]
   * "kitaplaşır"->["kitap", "kitaplaş"]
   * "kitaplaş"  ->["kitap", "kitaplaş"]
   * "arattıragörür" -> ["ara","arat","arattır","arattıragör"]
   * </pre>
   */
  public List<String> getLemmas() {
    List<String> lemmas = new ArrayList<>(groupBoundaries.length);
    lemmas.add(item.root);

    if (groupBoundaries.length > 1) {
      String previousStem = getGroup(0).surfaceForm();
      String bareStem = previousStem;
      if (previousStem.endsWith("ğ") && (item.root.endsWith("k") || item.root.endsWith("g"))) {
        bareStem =
            previousStem.substring(0, previousStem.length() - 1)
                + item.root.charAt(item.root.length() - 1);
      }

      for (int i = 1; i < groupBoundaries.length; i++) {
        MorphemeGroup ig = getGroup(i);
        String surface = ig.morphemes.get(0).surface;

        String lemma;
        if (!surface.isEmpty()) {
          lemma = previousStem + surface;
          if (surface.endsWith("ğ")) {
            lemma = lemma.substring(0, lemma.length() - 1) + "k";
          }
        } else {
          lemma = bareStem;
        }
        if (!lemmas.contains(lemma)) {
          lemmas.add(lemma);
        }
        if (i + 1 < groupBoundaries.length) {
          String igSurf = ig.surfaceForm();
          if (!igSurf.isEmpty()) {
            previousStem = previousStem + igSurf;
            bareStem = igSurf.equals(surface) ? lemma : previousStem;
          }
        }
      }
    }
    return lemmas;
  }

  @Override
  public String toString() {
    return formatLong();
  }

  public String formatLexical() {
    return AnalysisFormatters.DEFAULT_LEXICAL.format(this);
  }

  /**
   * Formats only the morphemes. Dictionary item information is not included.
   *
   * @return formatted
   */
  public String formatMorphemesLexical() {
    return AnalysisFormatters.DEFAULT_LEXICAL_ONLY_MORPHEMES.format(this);
  }

  public PrimaryPos getPos() {
    return getGroup(groupCount() - 1).getPos();
  }

  public String formatLong() {
    return AnalysisFormatters.DEFAULT.format(this);
  }

  public int groupCount() {
    return groupBoundaries.length;
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (o == null || getClass() != o.getClass()) {
      return false;
    }

    SingleAnalysis that = (SingleAnalysis) o;

    if (hash != that.hash) {
      return false;
    }
    if (!item.equals(that.item)) {
      return false;
    }
    if (!Objects.equals(mweType, that.mweType)) {
      return false;
    }
    return morphemeDataList.equals(that.morphemeDataList);
  }

  @Override
  public int hashCode() {
    return hash;
  }
}
