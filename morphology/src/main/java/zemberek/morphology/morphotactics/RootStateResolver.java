package zemberek.morphology.morphotactics;

import java.util.Map;
import zemberek.core.turkish.PhoneticAttribute;
import zemberek.core.turkish.RootAttribute;
import zemberek.morphology.lexicon.DictionaryItem;

/**
 * Resolves the initial {@link MorphemeState} for a given {@link DictionaryItem} and stem phonetic
 * attributes.
 */
final class RootStateResolver {

  private final MorphotacticStates s;
  private final Map<String, MorphemeState> specialItemStates;

  RootStateResolver(MorphotacticStates states) {
    this.s = states;
    this.specialItemStates = Map.ofEntries(
        Map.entry("değil_Verb", states.nVerbDegil_S),
        Map.entry("imek_Verb", states.imekRoot_S),
        Map.entry("su_Noun", states.nounSuRoot_S),
        Map.entry("akarsu_Noun", states.nounSuRoot_S),
        Map.entry("aksu_Noun", states.nounSuRoot_S),
        Map.entry("karasu_Noun", states.nounSuRoot_S),
        Map.entry("tatlısu_Noun", states.nounSuRoot_S),
        Map.entry("özsu_Noun", states.nounSuRoot_S),
        Map.entry("atıksu_Noun", states.nounSuRoot_S),
        Map.entry("pissu_Noun", states.nounSuRoot_S),
        Map.entry("bengisu_Noun", states.nounSuRoot_S),
        Map.entry("öyle_Adv", states.advForVerbDeriv_ST),
        Map.entry("böyle_Adv", states.advForVerbDeriv_ST),
        Map.entry("şöyle_Adv", states.advForVerbDeriv_ST));
  }

  MorphemeState resolve(
      DictionaryItem item,
      AttributeSet<PhoneticAttribute> phoneticAttributes) {

    MorphemeState root = specialItemStates.get(item.id);
    if (root != null) {
      return root;
    }

    // Verbs like "aramak" drop their last vowel before progressive "-Iyor".
    if (phoneticAttributes.contains(PhoneticAttribute.LastLetterDropped)) {
      return s.verbRoot_VowelDrop_S;
    }

    if (item.hasAttribute(RootAttribute.Reciprocal)) {
      return s.vImplicitRecipRoot_S;
    }

    if (item.hasAttribute(RootAttribute.Reflexive)) {
      return s.vImplicitReflexRoot_S;
    }

    if (item.hasAttribute(RootAttribute.CompoundP3sgRoot)) {
      return s.nounCompoundRoot_S;
    }

    return switch (item.primaryPos) {
      case Noun -> switch (item.secondaryPos) {
        case ProperNoun, Email, Url, HashTag, Mention -> s.nounProper_S;
        case Abbreviation -> s.nounAbbrv_S;
        case Emoticon, RomanNumeral -> s.nounNoSuffix_S;
        default -> s.noun_S;
      };
      case Adjective -> s.adjectiveRoot_ST;
      case Pronoun -> switch (item.secondaryPos) {
        case PersonalPron -> s.pronPers_S;
        case DemonstrativePron -> s.pronDemons_S;
        case QuantitivePron -> s.pronQuant_S;
        case QuestionPron -> s.pronQues_S;
        case ReflexivePron -> s.pronReflex_S;
        default -> s.pronQuant_S;
      };
      case Adverb -> s.advRoot_ST;
      case Conjunction -> s.conjRoot_ST;
      case Question -> s.questionRoot_S;
      case Interjection -> s.interjRoot_ST;
      case Verb -> s.verbRoot_S;
      case Punctuation -> s.puncRoot_ST;
      case Determiner -> s.detRoot_ST;
      case PostPositive -> s.postpRoot_ST;
      case Numeral -> s.numeralRoot_ST;
      case Duplicator -> s.dupRoot_ST;
      default -> s.noun_S;
    };
  }
}
