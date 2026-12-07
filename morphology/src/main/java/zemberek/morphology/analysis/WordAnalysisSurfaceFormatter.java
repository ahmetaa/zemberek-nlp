package zemberek.morphology.analysis;

import java.util.Locale;
import zemberek.core.turkish.PrimaryPos;
import zemberek.core.turkish.RootAttribute;
import zemberek.core.turkish.SecondaryPos;
import zemberek.core.turkish.Turkish;
import zemberek.core.turkish.TurkishAlphabet;
import zemberek.morphology.lexicon.DictionaryItem;

public class WordAnalysisSurfaceFormatter {

  /**
   * Formats the morphological analysis result's surface form. Zemberek analyzer uses lowercase
   * letters during operation. This methods creates the properly formatted surface form of an
   * analysis. For example this method returns [Ankara'ya] for the analysis of [ankaraya]
   *
   * @return formatted word analysis.
   */
  public String format(SingleAnalysis analysis, String apostrophe) {
    boolean quote = apostropheRequired(analysis);
    return join(baseForm(analysis, quote), analysis.getEnding(), quote, apostrophe);
  }

  public String format(SingleAnalysis analysis) {
    return format(analysis, null);
  }

  private String baseForm(SingleAnalysis analysis, boolean quote) {
    DictionaryItem item = analysis.getDictionaryItem();
    // because NoQuote is only used in Proper nouns, we can use the lemma. Otherwise root form is used
    // because it may be different than DictionaryItem. For example lemma is `kitap` but stem in analysis is
    // `kitab`
    return (quote || item.hasAttribute(RootAttribute.NoQuote))
        ? item.normalizedLemma()
        : analysis.getStem();
  }

  private String join(String base, String ending, boolean quote, String apostrophe) {
    if (ending.isEmpty()) {
      return base;
    }
    return quote ? base + (apostrophe != null ? apostrophe : "'") + ending : base + ending;
  }

  private boolean apostropheRequired(SingleAnalysis analysis) {
    DictionaryItem item = analysis.getDictionaryItem();
    if (item.hasAttribute(RootAttribute.NoQuote)) {
      return false;
    }
    return item.secondaryPos == SecondaryPos.ProperNoun
        || item.secondaryPos == SecondaryPos.Abbreviation
        || item.secondaryPos == SecondaryPos.Date
        || item.secondaryPos == SecondaryPos.Clock
        || (item.primaryPos == PrimaryPos.Numeral && item.hasAttribute(RootAttribute.Runtime));
  }

  /**
   * This method changes the case of the format of the morphological analysis result's surface form.
   * For example, for inputs ["ankaraya" and CaseType.UPPER_CASE] this method returns [ANKARA'YA]
   * Only LOWER_CASE, UPPER_CASE, TITLE_CASE and UPPER_CASE_ROOT_LOWER_CASE_ENDING are supported.
   * For other case options, returns empty string.
   *
   * @param analysis Morphological analysis result.
   * @param type case type.
   * @return formatted result or empty string.
   */
  public String formatToCase(SingleAnalysis analysis, CaseType type, String apostrophe) {
    Locale stemLocale = analysis.getDictionaryItem().hasAttribute(RootAttribute.LocaleEn)
        ? Locale.ENGLISH : Turkish.LOCALE;
    boolean quote = apostropheRequired(analysis);
    String base = baseForm(analysis, quote);
    String ending = analysis.getEnding();
    return switch (type) {
      case DEFAULT_CASE -> join(base, ending, quote, apostrophe);
      case LOWER_CASE -> join(
          base.toLowerCase(stemLocale), ending.toLowerCase(Turkish.LOCALE), quote, apostrophe);
      case UPPER_CASE -> join(
          base.toUpperCase(stemLocale), ending.toUpperCase(Turkish.LOCALE), quote, apostrophe);
      case TITLE_CASE -> Turkish.capitalize(join(base, ending, quote, apostrophe));
      case UPPER_CASE_ROOT_LOWER_CASE_ENDING -> join(
          analysis.getDictionaryItem().normalizedLemma().toUpperCase(stemLocale),
          ending, quote, apostrophe);
      default -> "";
    };
  }

  public String formatToCase(SingleAnalysis analysis, CaseType type) {
    return formatToCase(analysis, type, null);
  }


  //TODO: write tests.
  public boolean canBeFormatted(SingleAnalysis analysis, CaseType type) {
    boolean proper = analysis.getDictionaryItem().secondaryPos == SecondaryPos.ProperNoun ||
        analysis.getDictionaryItem().secondaryPos == SecondaryPos.Abbreviation;
    switch (type) {
      case LOWER_CASE:
        return !proper;
      case UPPER_CASE:
      case TITLE_CASE:
      case DEFAULT_CASE:
        return true;
      case UPPER_CASE_ROOT_LOWER_CASE_ENDING:
        return proper;
      default:
        return false;
    }
  }

  /**
   * Guesses the current case type of the word.
   * <pre>
   * for example,
   * "ankaraya"  -> CaseType.LOWER_CASE
   * "Ankara'ya" -> CaseType.TITLE_CASE
   * "ANKARAYA"  -> CaseType.UPPER_CASE
   * "anKAraYA"  -> CaseType.MIXED_CASE
   * "ANKARA'ya" -> CaseType.UPPER_CASE_ROOT_LOWER_CASE_ENDING
   * "12"        -> CaseType.DEFAULT_CASE
   * "12'de"     -> CaseType.LOWER_CASE
   * "A"         -> CaseType.UPPER_CASE
   * "A1"        -> CaseType.UPPER_CASE
   * </pre>
   *
   * @param input input word
   * @return guessed CaseType
   */
  public CaseType guessCase(String input) {
    boolean firstLetterUpperCase = false;
    int lowerCaseCount = 0;
    int upperCaseCount = 0;
    int letterCount = 0;

    for (int i = 0; i < input.length(); i++) {
      char c = input.charAt(i);
      if (!Character.isAlphabetic(c)) {
        continue;
      }
      if (i == 0) {
        firstLetterUpperCase = Character.isUpperCase(c);
        if (firstLetterUpperCase) {
          upperCaseCount++;
        } else {
          lowerCaseCount++;
        }
      } else {
        if (Character.isUpperCase(c)) {
          upperCaseCount++;
        } else if (Character.isLowerCase(c)) {
          lowerCaseCount++;
        }
      }
      letterCount++;
    }
    if (letterCount == 0) {
      return CaseType.DEFAULT_CASE;
    }
    if (letterCount == lowerCaseCount) {
      return CaseType.LOWER_CASE;
    }
    if (letterCount == upperCaseCount) {
      return CaseType.UPPER_CASE;
    }
    if (firstLetterUpperCase && letterCount == lowerCaseCount + 1) {
      return CaseType.TITLE_CASE;
    }
    String normalized = TurkishAlphabet.INSTANCE.normalizeApostrophe(input);
    int apostropheIndex = normalized.lastIndexOf('\'');
    if (apostropheIndex > 0 && apostropheIndex < normalized.length() - 1) {
      if (guessCase(normalized.substring(0, apostropheIndex)) == CaseType.UPPER_CASE &&
          guessCase(normalized.substring(apostropheIndex + 1)) == CaseType.LOWER_CASE) {
        return CaseType.UPPER_CASE_ROOT_LOWER_CASE_ENDING;
      }
    }
    return CaseType.MIXED_CASE;
  }

  public enum CaseType {
    DEFAULT_CASE, // numbers are considered default case.
    LOWER_CASE,
    UPPER_CASE,
    TITLE_CASE,
    UPPER_CASE_ROOT_LOWER_CASE_ENDING,
    MIXED_CASE,
  }

}
