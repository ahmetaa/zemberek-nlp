package zemberek.morphology.old_ambiguity;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import zemberek.core.io.Strings;

public abstract class AbstractDisambiguator {

  public static final String NO_IG = "NO_IG";
  public static final String START_IG = "START_IG";
  public static final String END_IG = "END_IG";
  public static final String END_SENTENCE = "</s> </s>";
  public static final String BEGIN_SENTENCE = "</s> </s>";

  static Pattern WHITE_SPACE = Pattern.compile("\\s");
  static Set<String> ignoreLines = Set.of(
      "<DOC>", "</DOC>", "<TITLE>", "</TITLE>", "<S>", "<doc>", "</doc>", "<title>", "</title>",
      "<s>");
  static String END_SENTENCE_TAG = "</S>";

  public static class WordData {

    public static WordData SENTENCE_END = new WordData(END_SENTENCE);
    public static WordData SENTENCE_BEGIN = new WordData(BEGIN_SENTENCE);
    public String word;
    public String correctParse;
    public List<String> ambiguousAnalyses = new ArrayList<>();

    WordData(String line) {
      int i = 0;
      for (String s : WHITE_SPACE.split(line)) {
        s = s.trim();
        if (s.isEmpty()) {
          continue;
        }
        if (i == 0) {
          this.word = s;
        } else {
          ambiguousAnalyses.add(s);
        }
        if (i == 1) {
          this.correctParse = s;
        }
        i++;
      }
    }

    @Override
    public String toString() {
      return "WordData{" +
          "word='" + word + '\'' +
          ", correctParse='" + correctParse + '\'' +
          ", ambiguousAnalysis=" + ambiguousAnalyses +
          '}';
    }
  }

  public static class SentenceData {

    public List<WordData> allWordAnalyses;
    public LinkedList<String> correctParse = new LinkedList<>();
    public LinkedList<List<String>> allParse = new LinkedList<>();

    SentenceData(List<WordData> allWordAnalyses) {
      this.allWordAnalyses = allWordAnalyses;
      for (WordData word : allWordAnalyses) {
        correctParse.add(word.correctParse);
      }
      for (WordData word : allWordAnalyses) {
        allParse.add(word.ambiguousAnalyses);
      }
    }

    public String sentence() {
      List<String> sentence = new ArrayList<>();
      for (WordData s : allWordAnalyses) {
        sentence.add(s.word);
      }
      return String.join(" ", sentence);
    }

    public int size() {
      return allWordAnalyses.size();
    }
  }

  public static class DataSet implements Iterable<SentenceData> {

    public List<SentenceData> sentences;

    DataSet(List<SentenceData> sentences) {
      this.sentences = sentences;
    }

    int tokenCount() {
      int tc = 0;
      for (SentenceData sentence : sentences) {
        tc += sentence.allWordAnalyses.size();
      }
      return tc;
    }

    @Override
    public Iterator<SentenceData> iterator() {
      return sentences.iterator();
    }
  }

  /**
   * Loads ambiguous sentences from a file.
   * File is CWB formatted.
   */
  public static class DataSetLoader {

    public List<SentenceData> sentences = new ArrayList<>();
    public List<WordData> currentWords = new ArrayList<>();

    public static DataSet load(Path path) throws IOException {
      DataSetLoader loader = new DataSetLoader();
      try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
        String line;
        while ((line = reader.readLine()) != null) {
          if (!loader.processLine(line)) {
            break;
          }
        }
      }
      return loader.getResult();
    }

    public boolean processLine(String s) {
      s = s.trim();
      String first = Strings.subStringUntilFirst(s, " ");
      if (ignoreLines.contains(first)) {
        return true;
      }
      if (first.equalsIgnoreCase(END_SENTENCE_TAG)) {
        sentences.add(new SentenceData(currentWords));
        currentWords = new ArrayList<>();
      } else {
        currentWords.add(new WordData(s));
      }
      return true;
    }

    public DataSet getResult() {
      return new DataSet(sentences);
    }
  }

  protected static class WordParse {

    public String root;
    public String all;
    public List<String> igs;
    public String allIgs;

    public WordParse(String parseString) {

      if (!parseString.contains("+")) {
        root = parseString;
        igs = new ArrayList<>();
        allIgs = "";
      } else {
        if (parseString.startsWith("+")) {
          root = "+";
          igs = new ArrayList<>(List.of("+Punc"));
          allIgs = "+Punc";

        } else {
          root = Strings.subStringUntilFirst(parseString, "+");
          String rest = "+" + Strings.subStringAfterFirst(parseString, "+");
          String igsStr = rest.replaceAll("\\^DB", " ");
          igs = Arrays.stream(igsStr.split(" "))
              .map(String::trim)
              .filter(s -> !s.isEmpty())
              .toList();
          allIgs = rest.replaceAll("\\^DB", " ");
        }
      }
      all = parseString;
    }

    String getLastIg() {
      if (igs.size() == 0) {
        return NO_IG;
      }
      return igs.get(igs.size() - 1);
    }
  }


}
