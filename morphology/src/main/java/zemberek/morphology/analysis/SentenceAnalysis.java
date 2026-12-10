package zemberek.morphology.analysis;

import java.util.Iterator;
import java.util.List;
import java.util.stream.Collectors;
import zemberek.morphology.analysis.mwe.MweSpan;

/**
 * This class holds the result of a morphological analysis and disambiguation results of words in
 * a sentence.
 */
public class SentenceAnalysis implements Iterable<SentenceWordAnalysis> {

  private final String sentence;
  private final List<SentenceWordAnalysis> wordAnalyses;
  private final List<MweSpan> mweSpans;

  public SentenceAnalysis(
      String sentence,
      List<SentenceWordAnalysis> wordAnalyses) {
    this(sentence, wordAnalyses, List.of());
  }

  public SentenceAnalysis(
      String sentence,
      List<SentenceWordAnalysis> wordAnalyses,
      List<MweSpan> mweSpans) {
    this.sentence = sentence;
    this.wordAnalyses = wordAnalyses;
    this.mweSpans = mweSpans == null ? List.of() : List.copyOf(mweSpans);
  }

  /**
   * Returns stand-off Multi-Word Expression spans recognized in this sentence (including both
   * Layer-1 contiguous MWEs and Layer-2 contiguous/discontinuous LVCs and verbal idioms), or an
   * empty list when MWE recognition is disabled or no MWEs occur.
   */
  public List<MweSpan> getMweSpans() {
    return mweSpans;
  }

  public int size() {
    return wordAnalyses.size();
  }

  public String getSentence() {
    return sentence;
  }

  @Override
  public Iterator<SentenceWordAnalysis> iterator() {
    return wordAnalyses.iterator();
  }

  /**
   * Returns a list of SentenceWordAnalysis objects. Objects holds all and best analysis of a token
   * in the sentence.
   *
   * @return SentenceWordAnalysis list.
   */
  public List<SentenceWordAnalysis> getWordAnalyses() {
    return wordAnalyses;
  }

  /**
   * Returns a list of SentenceWordAnalysis objects. Objects holds all and best analysis of a token
   * in the sentence.
   *
   * @return SentenceWordAnalysis list.
   * @deprecated Use {@link #getWordAnalyses()}. This will be removed in 0.16.0
   */
  @Deprecated
  public List<SentenceWordAnalysis> parseEntries() {
    return wordAnalyses;
  }

  /**
   * Returns only the best SingleAnalysis results for each token in the sentence.
   * If used wants to access word string,
   */
  public List<SingleAnalysis> bestAnalysis() {
    return wordAnalyses.stream().map(s -> s.bestAnalysis).collect(Collectors.toList());
  }

  /**
   * Returns all analyses of all words as a list.
   */
  public List<WordAnalysis> ambiguousAnalysis() {
    return wordAnalyses.stream().map(s -> s.wordAnalysis).collect(Collectors.toList());
  }

  /**
   * Returns all analyses of all words as a list.
   * @deprecated Use {@link #ambiguousAnalysis()}. This will be removed in 0.16.0
   */
  @Deprecated
  public List<WordAnalysis> allAnalyses() {
    return wordAnalyses.stream().map(s -> s.wordAnalysis).collect(Collectors.toList());
  }


}
