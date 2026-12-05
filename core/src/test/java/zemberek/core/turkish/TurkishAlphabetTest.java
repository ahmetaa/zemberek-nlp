package zemberek.core.turkish;

import org.junit.Assert;
import org.junit.Test;

public class TurkishAlphabetTest {

  @Test
  public void isVowelTest() {
    TurkishAlphabet alphabet = TurkishAlphabet.INSTANCE;
    String vowels = "aeiuüıoöâîû";
    for (char c : vowels.toCharArray()) {
      Assert.assertTrue(alphabet.isVowel(c));
    }
    String nonvowels = "bcçdfgğjklmnprştvxwzq.";
    for (char c : nonvowels.toCharArray()) {
      Assert.assertFalse(alphabet.isVowel(c));
    }
  }

  @Test
  public void vowelCountTest() {
    TurkishAlphabet alphabet = TurkishAlphabet.INSTANCE;
    String[] entries = {"a", "aa", "", "bb", "bebaba"};
    int[] expCounts = {1, 2, 0, 0, 3};
    int i = 0;
    for (String entry : entries) {
      Assert.assertEquals(expCounts[i++], alphabet.vowelCount(entry));
    }
  }

  @Test
  public void voiceTest() {
    TurkishAlphabet alphabet = TurkishAlphabet.INSTANCE;
    String iStr = "çÇgGkKpPtTaAbB";
    String oStr = "cCğĞğĞbBdDaAbB";
    for (int i = 0; i < iStr.length(); i++) {
      char in = iStr.charAt(i);
      char outExpected = oStr.charAt(i);
      Assert.assertEquals("",
          String.valueOf(outExpected),
          String.valueOf(alphabet.voice(in)));
    }
  }

  @Test
  public void devoiceTest() {
    TurkishAlphabet alphabet = TurkishAlphabet.INSTANCE;
    String iStr = "bBcCdDgGğĞaAkK";
    String oStr = "pPçÇtTkKkKaAkK";
    for (int i = 0; i < iStr.length(); i++) {
      char in = iStr.charAt(i);
      char outExpected = oStr.charAt(i);
      Assert.assertEquals("",
          String.valueOf(outExpected),
          String.valueOf(alphabet.devoice(in)));
    }
  }

  @Test
  public void circumflexTest() {
    TurkishAlphabet alphabet = TurkishAlphabet.INSTANCE;
    String iStr = "abcâîûÂÎÛ fg12";
    String oStr = "abcaiuAİU fg12";
    Assert.assertEquals(oStr, alphabet.normalizeCircumflex(iStr));
  }

  @Test
  public void toAsciiTest() {
    TurkishAlphabet alphabet = TurkishAlphabet.INSTANCE;
    String iStr = "abcçğıiİIoöüşâîûÂÎÛz";
    String oStr = "abccgiiIIoousaiuAIUz";
    Assert.assertEquals(oStr, alphabet.toAscii(iStr));
  }

  @Test
  public void equalsIgnoreDiacritics() {
    TurkishAlphabet alphabet = TurkishAlphabet.INSTANCE;
    String[] a = {"siraci", "ağac", "ağaç"};
    String[] b = {"şıracı", "ağaç", "agac"};
    for (int i = 0; i < a.length; i++) {
      Assert.assertTrue(alphabet.equalsIgnoreDiacritics(a[i], b[i]));
    }
  }

  @Test
  public void vowelHarmonyA() {
    TurkishAlphabet alphabet = TurkishAlphabet.INSTANCE;
    String[] a = {"elma", "kedi", "turp", "yap", "gel"};
    String[] b = {"lar", "cik", "un", "abil", "ebil"};
    for (int i = 0; i < a.length; i++) {
      Assert.assertTrue(alphabet.checkVowelHarmonyA(a[i], b[i]));
    }
  }

  @Test
  public void vowelHarmonyA2() {
    TurkishAlphabet alphabet = TurkishAlphabet.INSTANCE;
    String[] a = {"elma", "kedi", "turp", "gel", "yap"};
    String[] b = {"ler", "cık", "in", "abil", "ebil"};
    for (int i = 0; i < a.length; i++) {
      Assert.assertFalse(alphabet.checkVowelHarmonyA(a[i], b[i]));
    }
  }

  @Test
  public void vowelHarmonyI1() {
    TurkishAlphabet alphabet = TurkishAlphabet.INSTANCE;
    String[] a = {"elma", "kedi", "turp", "gel", "gör", "bak", "koş"};
    String[] b = {"yı", "yi", "u", "iyor", "üyor", "ıyor", "uyor"};
    for (int i = 0; i < a.length; i++) {
      Assert.assertTrue(alphabet.checkVowelHarmonyI(a[i], b[i]));
    }
  }

  @Test
  public void vowelHarmonyI2() {
    TurkishAlphabet alphabet = TurkishAlphabet.INSTANCE;
    String[] a = {"elma", "kedi", "turp", "koş", "gel", "bak"};
    String[] b = {"yu", "yü", "ı", "iyor", "ıyor", "iyor"};
    for (int i = 0; i < a.length; i++) {
      Assert.assertFalse(alphabet.checkVowelHarmonyI(a[i], b[i]));
    }
  }

  @Test
  public void foreignDiacriticsAndUndefinedConsonantTest() {
    TurkishAlphabet alphabet = TurkishAlphabet.INSTANCE;
    Assert.assertEquals("İİİİiiii", alphabet.foreignDiacriticsToTurkish("ÌÍÎÏìíîï"));
    Assert.assertEquals("ile", alphabet.foreignDiacriticsToTurkish("Île").toLowerCase(Turkish.LOCALE));

    Assert.assertFalse(TurkicLetter.UNDEFINED.isConsonant());
    Assert.assertFalse(alphabet.getLetter('1').isConsonant());
    Assert.assertFalse(alphabet.getLetter('.').isConsonant());
    Assert.assertFalse(alphabet.getFirstLetter("").isConsonant());
    Assert.assertFalse(alphabet.getLetter('a').isConsonant());
    Assert.assertTrue(alphabet.getLetter('k').isConsonant());
    Assert.assertTrue(alphabet.getLetter('Ş').isConsonant());
  }

  @Test
  public void startsWithDiacriticsIgnoredTest() {
    TurkishAlphabet alphabet = TurkishAlphabet.INSTANCE;
    String[] a = {"siraci", "çağlayan"};
    String[] b = {"şıracı", "cag"};
    for (int i = 0; i < a.length; i++) {
      Assert.assertTrue(alphabet.startsWithIgnoreDiacritics(a[i], b[i]));
    }
  }

  @Test
  public void turkishCharCaseConversionTest() {
    Assert.assertEquals('ı', Turkish.toLower('I'));
    Assert.assertEquals('i', Turkish.toLower('İ'));
    Assert.assertEquals('ş', Turkish.toLower('Ş'));
    Assert.assertEquals('İ', Turkish.toUpper('i'));
    Assert.assertEquals('I', Turkish.toUpper('ı'));
    Assert.assertEquals('Ğ', Turkish.toUpper('ğ'));
  }

  @Test
  public void stripApostrophesAndCanonicalAsciiMatchTest() {
    TurkishAlphabet alphabet = TurkishAlphabet.INSTANCE;
    Assert.assertEquals("Ankarada", alphabet.stripApostrophes("Ankara'da"));
    Assert.assertEquals("İstanbulda", alphabet.stripApostrophes("İstanbul’da"));
    Assert.assertEquals("kitap", alphabet.stripApostrophes("kitap"));

    Assert.assertTrue(alphabet.matchesCanonicalOrAscii("birkaç", "birkaç", false));
    Assert.assertTrue(alphabet.matchesCanonicalOrAscii("birkac", "birkaç", false));
    Assert.assertTrue(alphabet.matchesCanonicalOrAscii("birkacimiz", "birkaç", true));
    // One-way only: diacritic in input must not match plain ASCII in canonical.
    Assert.assertFalse(alphabet.matchesCanonicalOrAscii("bırkac", "birkaç", false));

    Assert.assertTrue(alphabet.stripsExplicitTurkishDiacritic("göğüs", "gögüs"));
    Assert.assertTrue(alphabet.stripsExplicitTurkishDiacritic("şeker", "seker"));
    Assert.assertFalse(alphabet.stripsExplicitTurkishDiacritic("sıkıntı", "sikinti"));
  }

  @Test
  public void startsWithIgnoreDiacriticsWithOffsetTest() {
    TurkishAlphabet alphabet = TurkishAlphabet.INSTANCE;
    Assert.assertTrue(alphabet.startsWithIgnoreDiacritics("kitapçığa", 5, "ciga"));
    Assert.assertTrue(alphabet.startsWithIgnoreDiacritics("kitapçığa", 5, "çığ"));
    Assert.assertFalse(alphabet.startsWithIgnoreDiacritics("kitapçığa", 5, "çığax"));
    Assert.assertTrue(alphabet.startsWithIgnoreDiacritics("kitap", 5, ""));
    Assert.assertFalse(alphabet.startsWithIgnoreDiacritics("kitap", 5, "a"));
  }

}
