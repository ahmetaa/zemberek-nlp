package zemberek.core.hash;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import org.junit.Assert;
import org.junit.Ignore;
import org.junit.Test;
import zemberek.core.io.TestUtil;

public class CompactMphfTest {

  @Test
  public void emptyMphfBehavesSafely() throws IOException {
    CompactMphf empty = CompactMphf.generateStrings(Collections.emptyList());
    Assert.assertEquals(0, empty.size());
    Assert.assertEquals(0, empty.getLevelCount());
    Assert.assertEquals(0.0, empty.averageBitsPerKey(), 0.0);

    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    empty.serialize(bos);
    CompactMphf reloaded =
        CompactMphf.deserialize(new DataInputStream(new ByteArrayInputStream(bos.toByteArray())));
    Assert.assertEquals(0, reloaded.size());

    try {
      reloaded.get("any");
      Assert.fail("Querying an empty CompactMphf must throw IllegalStateException.");
    } catch (IllegalStateException expected) {
      // expected
    }
  }

  @Test
  public void stringAndProviderBijectionAcrossSizes() throws IOException {
    int[] sizes = {1, 2, 3, 10, 64, 1_000, 50_000, 100_000};
    for (int n : sizes) {
      List<String> keys = new ArrayList<>(TestUtil.uniqueStrings(n, 7));
      CompactMphf fromStrings = CompactMphf.generateStrings(keys);
      CompactMphf fromProvider = CompactMphf.generate(new StringHashKeyProvider(keys));

      Assert.assertEquals(n, fromStrings.size());
      assertBijection(fromStrings, keys);

      for (String k : keys) {
        Assert.assertEquals(fromStrings.get(k), fromProvider.get(k));
        Assert.assertEquals(fromStrings.get(k), fromStrings.getFromSignature(CompactMphf.hash64(k)));
      }
      if (n >= 50_000) {
        Assert.assertTrue(
            "Expected <= 3.25 bits/key, got " + fromStrings.averageBitsPerKey(),
            fromStrings.averageBitsPerKey() <= 3.25);
      }
    }
  }

  @Test
  public void intArrayAndTupleOverloadsMatch() {
    int[] limits = {1, 2, 10, 1_000, 50_000};
    for (int n : limits) {
      int[][] keys2 = new int[n][2];
      int[][] keys3 = new int[n][3];
      for (int i = 0; i < n; i++) {
        keys2[i][0] = i * 31 - 7;
        keys2[i][1] = ~i;
        keys3[i][0] = i;
        keys3[i][1] = i ^ 0x5A5A5A5A;
        keys3[i][2] = -i;
      }

      CompactMphf mphf2 = CompactMphf.generate(new IntArrayKeyProvider(keys2));
      BitSet seen2 = new BitSet(n);
      for (int[] k : keys2) {
        int slot = mphf2.get(k);
        Assert.assertEquals(slot, mphf2.get(k[0], k[1], 0));
        int[] padded = {-99, k[0], k[1], 99};
        Assert.assertEquals(slot, mphf2.get(padded, 1, 3, 0));
        Assert.assertFalse(seen2.get(slot));
        seen2.set(slot);
      }
      Assert.assertEquals(n, seen2.cardinality());

      CompactMphf mphf3 = CompactMphf.generate(new IntArrayKeyProvider(keys3));
      BitSet seen3 = new BitSet(n);
      for (int[] k : keys3) {
        int slot = mphf3.get(k);
        Assert.assertEquals(slot, mphf3.get(k[0], k[1], k[2], 0));
        Assert.assertFalse(seen3.get(slot));
        seen3.set(slot);
      }
      Assert.assertEquals(n, seen3.cardinality());
    }
  }

  @Test
  public void multiPartStringLookupsMatchConcatenatedKeys() {
    String longPart = "ğüşiöçİ".repeat(90); // 630 chars > POW_P table size (512)
    String[] parts = {"", "15:", "Noun+A3sg-", "Verb+Past+A1sg", "çğıöşüİ", longPart};
    List<String> allConcat = new ArrayList<>();
    for (String p1 : parts) {
      for (String p2 : parts) {
        Assert.assertEquals(CompactMphf.hash64(p1 + p2), CompactMphf.hash64(p1, p2));
        for (String p3 : parts) {
          Assert.assertEquals(CompactMphf.hash64(p1 + p2 + p3), CompactMphf.hash64(p1, p2, p3));
          for (String p4 : parts) {
            String full = p1 + p2 + p3 + p4;
            Assert.assertEquals(CompactMphf.hash64(full), CompactMphf.hash64(p1, p2, p3, p4));
          }
        }
      }
    }

    String[][] fourTuples = {
        {"15:", "Noun+A3sg-", "Adj-", "Verb+Past"},
        {"2:", "kitap+Noun+A3sg+Pnon+Acc", "-", "okumak+Verb+Past+A3sg"},
        {"9:", "kitap", "-", "okumak"},
        {"3:", "", "-", ""},
        {"15:", "Noun-", longPart, "-end"}
    };
    for (String[] t : fourTuples) {
      allConcat.add(t[0] + t[1] + t[2] + t[3]);
    }
    CompactMphf mphf = CompactMphf.generateStrings(allConcat);
    for (String[] t : fourTuples) {
      String full = t[0] + t[1] + t[2] + t[3];
      int expected = mphf.get(full);
      Assert.assertEquals(expected, mphf.get(t[0] + t[1], t[2] + t[3]));
      Assert.assertEquals(expected, mphf.get(t[0], t[1] + t[2], t[3]));
      Assert.assertEquals(expected, mphf.get(t[0], t[1], t[2], t[3]));
    }
  }

  @Test
  public void primitiveLongKeysBijectionAndSerializationRoundTrip() throws IOException {
    int n = 40_000;
    Random rng = new Random(2026);
    long[] keys = new long[n];
    for (int i = 0; i < n; i++) {
      keys[i] = rng.nextLong();
    }
    CompactMphf mphf = CompactMphf.generateLongs(keys);
    Assert.assertEquals(n, mphf.size());

    Path tmp = Files.createTempFile("compact-mphf-", ".bin");
    try (var out = Files.newOutputStream(tmp)) {
      byte[] prefixHeader = {1, 2, 3, 4, 5, 6, 7};
      out.write(prefixHeader);
      mphf.serialize(out);
    }
    try {
      CompactMphf loaded = CompactMphf.deserialize(tmp, 7);
      Assert.assertEquals(n, loaded.size());
      Assert.assertEquals(mphf.getLevelCount(), loaded.getLevelCount());

      BitSet seen = new BitSet(n);
      for (long k : keys) {
        int slot = loaded.get(k);
        Assert.assertEquals(mphf.get(k), slot);
        Assert.assertTrue(slot >= 0 && slot < n);
        Assert.assertFalse(seen.get(slot));
        seen.set(slot);
      }
      Assert.assertEquals(n, seen.cardinality());
    } finally {
      Files.deleteIfExists(tmp);
    }
  }

  @Test(expected = IllegalArgumentException.class)
  public void duplicateKeysAreRejected() {
    CompactMphf.generateStrings(Arrays.asList("elma", "armut", "kiraz", "elma"));
  }

  @Test(expected = IOException.class)
  public void deserializeRejectsBadMagic() throws IOException {
    byte[] bad = {0, 1, 2, 3, 0, 0, 0, 1, 0, 0, 0, 0};
    CompactMphf.deserialize(new DataInputStream(new ByteArrayInputStream(bad)));
  }

  private static void assertBijection(CompactMphf mphf, List<String> keys) {
    int n = keys.size();
    BitSet seen = new BitSet(n);
    for (String key : keys) {
      int idx = mphf.get(key);
      Assert.assertTrue("Index out of range: " + idx, idx >= 0 && idx < n);
      Assert.assertFalse("Collision at index: " + idx, seen.get(idx));
      seen.set(idx);
    }
    Assert.assertEquals(n, seen.cardinality());
  }

  @Test
  @Ignore("Manual benchmark comparing CompactMphf vs MultiLevelMphf.")
  public void benchmarkAgainstMultiLevelMphf() {
    for (int n : new int[]{1_500, 50_000, 330_000, 1_000_000}) {
      List<String> keys = new ArrayList<>(n);
      String[][] tri = new String[n][3];
      for (int i = 0; i < n; i++) {
        tri[i][0] = "15:Noun+A3sg+Pnon-";
        tri[i][1] = "Adj+With-" + (i & 63) + "-";
        tri[i][2] = "kelime_" + i + "_Verb+Pos+Past";
        keys.add(tri[i][0] + tri[i][1] + tri[i][2]);
      }

      long t0 = System.nanoTime();
      MultiLevelMphf legacy = MultiLevelMphf.generate(new StringHashKeyProvider(keys));
      double legacyBuildMs = (System.nanoTime() - t0) / 1e6;

      t0 = System.nanoTime();
      CompactMphf modern = CompactMphf.generateStrings(keys);
      double modernBuildMs = (System.nanoTime() - t0) / 1e6;

      int reps = n <= 50_000 ? 150 : 20;
      long sink = 0;
      for (int w = 0; w < 3; w++) {
        for (String k : keys) {
          sink += legacy.get(k) + modern.get(k);
        }
      }

      long s1 = System.nanoTime();
      for (int r = 0; r < reps; r++) {
        for (String[] p : tri) {
          sink += legacy.get(p[0], p[1], p[2]);
        }
      }
      double legacyNs = (double) (System.nanoTime() - s1) / ((long) n * reps);

      long s2 = System.nanoTime();
      for (int r = 0; r < reps; r++) {
        for (String[] p : tri) {
          sink += modern.get(p[0], p[1], p[2]);
        }
      }
      double modernNs = (double) (System.nanoTime() - s2) / ((long) n * reps);

      System.out.printf(
          Locale.ROOT,
          "N=%-8d | build: %.1fms -> %.1fms (%.1fx) | bits/key: %.2f -> %.2f | 3-part get: %.1fns -> %.1fns (%.2fx) [sink=%d]%n",
          n,
          legacyBuildMs,
          modernBuildMs,
          legacyBuildMs / modernBuildMs,
          legacy.averageBitsPerKey(),
          modern.averageBitsPerKey(),
          legacyNs,
          modernNs,
          legacyNs / modernNs,
          sink);
    }
  }
}
