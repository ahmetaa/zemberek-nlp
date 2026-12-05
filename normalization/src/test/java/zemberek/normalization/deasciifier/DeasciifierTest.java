package zemberek.normalization.deasciifier;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Assert;
import org.junit.Test;

public class DeasciifierTest {

  @Test
  public void deasciifiesReferenceSentences() {
    for (int i = 0; i < TestDeasciifier.asciiStrings.length; i++) {
      Assert.assertEquals(
          "Mismatch on reference sentence " + (i + 1),
          TestDeasciifier.turkishStrings[i],
          Deasciifier.deasciify(TestDeasciifier.asciiStrings[i]));
    }
  }

  @Test
  public void saveAndLoadPatternTableRoundTrip() throws IOException {
    Path tmp = Files.createTempFile("deasciifier-patterns-", ".bin");
    try {
      Deasciifier.savePatternTable(tmp.toString());
      Deasciifier.loadPatternTable(tmp.toString());
      for (int i = 0; i < TestDeasciifier.asciiStrings.length; i++) {
        Assert.assertEquals(
            TestDeasciifier.turkishStrings[i],
            Deasciifier.deasciify(TestDeasciifier.asciiStrings[i]));
      }
    } finally {
      Files.deleteIfExists(tmp);
    }
  }
}
