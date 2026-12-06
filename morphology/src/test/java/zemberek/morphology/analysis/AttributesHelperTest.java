package zemberek.morphology.analysis;

import static zemberek.core.turkish.PhoneticAttribute.ExpectsConsonant;
import static zemberek.core.turkish.PhoneticAttribute.ExpectsVowel;
import static zemberek.core.turkish.PhoneticAttribute.FirstLetterConsonant;
import static zemberek.core.turkish.PhoneticAttribute.FirstLetterVowel;
import static zemberek.core.turkish.PhoneticAttribute.HasNoVowel;
import static zemberek.core.turkish.PhoneticAttribute.LastLetterConsonant;
import static zemberek.core.turkish.PhoneticAttribute.LastLetterVoiced;
import static zemberek.core.turkish.PhoneticAttribute.LastLetterVoiceless;
import static zemberek.core.turkish.PhoneticAttribute.LastLetterVoicelessStop;
import static zemberek.core.turkish.PhoneticAttribute.LastLetterVowel;
import static zemberek.core.turkish.PhoneticAttribute.LastVowelBack;
import static zemberek.core.turkish.PhoneticAttribute.LastVowelRounded;
import static zemberek.core.turkish.PhoneticAttribute.LastVowelUnrounded;

import org.junit.Assert;
import org.junit.Test;
import zemberek.core.turkish.PhoneticAttribute;
import zemberek.morphology.morphotactics.AttributeSet;

public class AttributesHelperTest {

  @Test
  public void vowellessSuffixClearsStaleVoicingAndLetterFlags() {
    AttributeSet<PhoneticAttribute> oku = AttributesHelper.getMorphemicAttributes("oku");
    AttributeSet<PhoneticAttribute> okut = AttributesHelper.getMorphemicAttributes("t", oku);
    Assert.assertTrue(okut.contains(LastVowelBack));
    Assert.assertTrue(okut.contains(LastVowelRounded));
    Assert.assertTrue(okut.contains(LastLetterConsonant));
    Assert.assertTrue(okut.contains(FirstLetterConsonant));
    Assert.assertTrue(okut.contains(HasNoVowel));
    Assert.assertTrue(okut.contains(LastLetterVoiceless));
    Assert.assertTrue(okut.contains(LastLetterVoicelessStop));
    Assert.assertFalse(okut.contains(LastLetterVowel));
    Assert.assertFalse(okut.contains(FirstLetterVowel));
    Assert.assertFalse(okut.contains(LastLetterVoiced));

    AttributeSet<PhoneticAttribute> kitap = AttributesHelper.getMorphemicAttributes("kitap");
    kitap.add(ExpectsVowel);
    kitap.add(ExpectsConsonant);
    AttributeSet<PhoneticAttribute> afterM = AttributesHelper.getMorphemicAttributes("m", kitap);
    Assert.assertTrue(afterM.contains(LastVowelBack));
    Assert.assertTrue(afterM.contains(LastVowelUnrounded));
    Assert.assertTrue(afterM.contains(LastLetterVoiced));
    Assert.assertFalse(afterM.contains(LastLetterVoiceless));
    Assert.assertFalse(afterM.contains(LastLetterVoicelessStop));
    Assert.assertFalse(afterM.contains(ExpectsVowel));
    Assert.assertFalse(afterM.contains(ExpectsConsonant));

    AttributeSet<PhoneticAttribute> afterS = AttributesHelper.getMorphemicAttributes("s", kitap);
    Assert.assertTrue(afterS.contains(LastLetterVoiceless));
    Assert.assertFalse(afterS.contains(LastLetterVoicelessStop));
    Assert.assertFalse(afterS.contains(LastLetterVoiced));
  }
}
