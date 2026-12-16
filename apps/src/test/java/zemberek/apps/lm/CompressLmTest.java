package zemberek.apps.lm;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import org.junit.Assert;
import org.junit.Test;
import zemberek.lm.compression.SmoothLm;

public class CompressLmTest {

  URL TINY_ARPA_URL = CompressLmTest.class.getClassLoader().getResource("lm/tiny.arpa");

  File getTinyArpaFile() throws IOException {
    File tmp = File.createTempFile("tiny", ".arpa");
    Files.copy(
        new File(TINY_ARPA_URL.getFile()).toPath(),
        tmp.toPath(),
        StandardCopyOption.REPLACE_EXISTING);
    return tmp;
  }

  @Test
  public void testConversion() throws IOException {
    File arpaFile = getTinyArpaFile();
    File sm = new File(System.currentTimeMillis() + "-test-lm.smooth");
    sm.deleteOnExit();
    new CompressLm().execute(
        "-in",
        arpaFile.getAbsolutePath(),
        "-out",
        sm.getAbsolutePath(),
        "-spaceUsage", "16-16-16");
    Assert.assertTrue(sm.exists());
    SmoothLm lm = SmoothLm.builder(sm).build();
    Assert.assertEquals(3, lm.getOrder());
  }
}
