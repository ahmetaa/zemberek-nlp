package zemberek.core.compression;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Assert;
import org.junit.Test;
import zemberek.core.collections.FloatValueMap;
import zemberek.core.data.CompressedWeights;
import zemberek.core.hash.CompactMphf;
import zemberek.core.io.IOUtil;

public class LossyIntLookupTest {

  @Test
  public void multiPartHashMatchesConcatenatedHash() {
    String[] parts = {"", "15:", "Noun+A3sg-", "Verb+Past+A1sg", "çğıöşüİ"};
    for (String p1 : parts) {
      for (String p2 : parts) {
        Assert.assertEquals(CompactMphf.hash64(p1 + p2), CompactMphf.hash64(p1, p2));
        for (String p3 : parts) {
          Assert.assertEquals(CompactMphf.hash64(p1 + p2 + p3), CompactMphf.hash64(p1, p2, p3));
          for (String p4 : parts) {
            Assert.assertEquals(
                CompactMphf.hash64(p1 + p2 + p3 + p4), CompactMphf.hash64(p1, p2, p3, p4));
          }
        }
      }
    }
  }

  @Test
  public void multiPartFloatLookupMatchesSingleKeyLookup() {
    FloatValueMap<String> map = new FloatValueMap<>();
    String longSuffix = "x".repeat(300);
    String[][] twoPart = {
        {"4:", "kitap+Noun+A3sg"},
        {"10:", "kitap"},
        {"17:Noun+A3sg-", "Verb+Pres"},
        {"20:0-", "Adj+çğıöşü"},
        {"long:", longSuffix}
    };
    String[][] threePart = {
        {"15:Noun+A3sg-", "Adj-", "Verb+Past"},
        {"15:<s>-", "Noun+A3pl+Loc-", "Verb+Narr+A3sg"},
        {"15:Verb-", "", "</s>"},
        {"15:long-", longSuffix, "-end"}
    };
    String[][] fourPart = {
        {"15:", "Noun+A3sg-", "Adj-", "Verb+Past"},
        {"2:", "kitap+Noun+A3sg+Pnon+Acc", "-", "okumak+Verb+Past+A3sg"},
        {"9:", "kitap", "-", "okumak"},
        {"3:", "", "-", ""},
        {"15:", "Noun-", longSuffix, "-end"}
    };

    float v = 1.25f;
    for (String[] kv : twoPart) {
      map.set(kv[0] + kv[1], v);
      v += 0.5f;
    }
    for (String[] kv : threePart) {
      map.set(kv[0] + kv[1] + kv[2], v);
      v += 0.5f;
    }
    for (String[] kv : fourPart) {
      map.set(kv[0] + kv[1] + kv[2] + kv[3], v);
      v += 0.5f;
    }

    LossyIntLookup lookup = LossyIntLookup.generate(map);
    CompressedWeights weights = new CompressedWeights(lookup);

    for (String[] kv : twoPart) {
      float expected = lookup.getAsFloat(kv[0] + kv[1]);
      Assert.assertEquals(expected, lookup.getAsFloat(kv[0], kv[1]), 0f);
      Assert.assertEquals(expected, weights.get(kv[0], kv[1]), 0f);
    }
    for (String[] kv : threePart) {
      float expected = lookup.getAsFloat(kv[0] + kv[1] + kv[2]);
      Assert.assertEquals(expected, lookup.getAsFloat(kv[0], kv[1], kv[2]), 0f);
      Assert.assertEquals(expected, weights.get(kv[0], kv[1], kv[2]), 0f);
    }
    for (String[] kv : fourPart) {
      float expected = lookup.getAsFloat(kv[0] + kv[1] + kv[2] + kv[3]);
      Assert.assertEquals(expected, lookup.getAsFloat(kv[0], kv[1], kv[2], kv[3]), 0f);
      Assert.assertEquals(expected, weights.get(kv[0], kv[1], kv[2], kv[3]), 0f);
    }

    // Absent keys should match single-string lookup (0f)
    Assert.assertEquals(0f, weights.get("4:", "nonexistent_key_12345"), 0f);
    Assert.assertEquals(0f, weights.get("15:absent1-", "absent2-", "absent3"), 0f);
    Assert.assertEquals(0f, weights.get("15:", "absent1-", "absent2-", "absent3"), 0f);
  }

  @Test
  public void full32BitFingerprintRejectsHighBitCollision() {
    // "evkjue".hashCode() - "aaaaaa".hashCode() == 0x08000000 (1 << 27):
    // identical low 27 bits, different bit 27, and in a 1-key MPHF both map to slot 0.
    String present = "aaaaaa";
    String absent27BitTwin = "evkjue";
    Assert.assertEquals(present.hashCode() & 0x7ffffff, absent27BitTwin.hashCode() & 0x7ffffff);
    Assert.assertNotEquals(present.hashCode(), absent27BitTwin.hashCode());

    FloatValueMap<String> single = new FloatValueMap<>();
    single.set(present, 42.5f);
    LossyIntLookup lookup = LossyIntLookup.generate(single);

    Assert.assertEquals(42.5f, lookup.getAsFloat(present), 0f);
    Assert.assertEquals(42.5f, lookup.getAsFloat("aaa", "aaa"), 0f);
    Assert.assertEquals(0f, lookup.getAsFloat(absent27BitTwin), 0f);
    Assert.assertEquals(0f, lookup.getAsFloat("evk", "jue"), 0f);
  }

  @Test
  public void serializationEmptyLookupAndBitmapCap() throws IOException {
    // Bitmap scales from 1 long (8 B) up to 32,768 longs (256 KiB cap)
    Assert.assertEquals(1, LossyIntLookup.bitmapLongCount(0));
    Assert.assertEquals(1, LossyIntLookup.bitmapLongCount(8));
    Assert.assertEquals(32_768, LossyIntLookup.bitmapLongCount(321_644));
    Assert.assertEquals(32_768, LossyIntLookup.bitmapLongCount(2_000_000));

    Path tmp = Files.createTempFile("lossy-lookup-", ".bin");
    try {
      // Empty lookup round-trip & query safety
      LossyIntLookup empty = LossyIntLookup.generate(new FloatValueMap<>());
      Assert.assertEquals(0, empty.size());
      Assert.assertEquals(0f, empty.getAsFloat("any"), 0f);
      Assert.assertEquals(0f, empty.getAsFloat("a", "b"), 0f);
      empty.serialize(tmp);
      try (DataInputStream dis = IOUtil.getDataInputStream(tmp)) {
        Assert.assertTrue(LossyIntLookup.checkStream(dis));
        LossyIntLookup reloadedEmpty = LossyIntLookup.deserialize(dis);
        Assert.assertEquals(0, reloadedEmpty.size());
        Assert.assertEquals(0f, reloadedEmpty.getAsFloat("any"), 0f);
      }

      // Non-empty round-trip
      FloatValueMap<String> map = new FloatValueMap<>();
      map.set("10:ev", 3.5f);
      map.set("P:PROPER", 6.25f);
      LossyIntLookup.generate(map).serialize(tmp);
      try (DataInputStream dis = IOUtil.getDataInputStream(tmp)) {
        Assert.assertTrue(LossyIntLookup.checkStream(dis));
        LossyIntLookup reloaded = LossyIntLookup.deserialize(dis);
        Assert.assertEquals(2, reloaded.size());
        Assert.assertEquals(3.5f, reloaded.getAsFloat("10:", "ev"), 0f);
        Assert.assertEquals(6.25f, reloaded.getAsFloat("P:PROPER"), 0f);
        Assert.assertEquals(0f, reloaded.getAsFloat("missing"), 0f);
      }

      // Legacy 0xcafebeef magic is cleanly rejected
      ByteArrayOutputStream bos = new ByteArrayOutputStream();
      new DataOutputStream(bos).writeInt(0xcafebeef);
      try (DataInputStream legacyDis =
          new DataInputStream(new ByteArrayInputStream(bos.toByteArray()))) {
        Assert.assertFalse(LossyIntLookup.checkStream(legacyDis));
        try {
          LossyIntLookup.deserialize(legacyDis);
          Assert.fail("Expected IllegalStateException for legacy 0xcafebeef magic");
        } catch (IllegalStateException expected) {
          Assert.assertTrue(expected.getMessage().contains("0xcafebeef"));
        }
      }
    } finally {
      Files.deleteIfExists(tmp);
    }
  }
}
