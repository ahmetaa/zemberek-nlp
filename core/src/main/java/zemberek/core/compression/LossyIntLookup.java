package zemberek.core.compression;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import zemberek.core.collections.FloatValueMap;
import zemberek.core.hash.CompactMphf;
import zemberek.core.io.Bytes;
import zemberek.core.io.IOUtil;

/**
 * Compact String-to-int/float lookup backed by {@link CompactMphf}, a full 32-bit
 * {@link String#hashCode()} fingerprint per slot, and an L2-cache-resident negative-filter bitmap
 * (capped at 256 KiB). False positives on absent keys require both an MPHF slot match and an exact
 * 32-bit hash collision.
 */
public class LossyIntLookup {

  public static final int MAGIC = 0xcafebef0;

  // Cap bitmap at 256 KiB (2^21 bits = 32,768 longs) so it stays hot in L2 cache;
  // scale down to smaller powers of two (~8-16 bits/key, min 1 long) for small lookups.
  private static final int MAX_BITMAP_LONGS = 1 << (21 - 6);
  private static final int[] POW31 = new int[256];

  static {
    POW31[0] = 1;
    for (int i = 1; i < POW31.length; i++) {
      POW31[i] = POW31[i - 1] * 31;
    }
  }

  private final CompactMphf mphf;
  private final int[] data; // interleaved [fingerprint, rawValue] pairs
  private final long[] fingerprintBitmap;

  private LossyIntLookup(CompactMphf mphf, int[] data) {
    this.mphf = mphf;
    this.data = data;
    long[] bitmap = new long[bitmapLongCount(data.length >>> 1)];
    int mask = bitmap.length - 1;
    for (int i = 0; i < data.length; i += 2) {
      int fp = data[i];
      bitmap[(fp >>> 6) & mask] |= (1L << fp);
    }
    this.fingerprintBitmap = bitmap;
  }

  static int bitmapLongCount(int keyCount) {
    if (keyCount <= 8) {
      return 1;
    }
    return Math.min(MAX_BITMAP_LONGS, Math.max(1, Integer.highestOneBit(keyCount - 1) >>> 2));
  }

  private static int pow31(int exp) {
    if (exp < POW31.length) {
      return POW31[exp];
    }
    int base = 31;
    int result = 1;
    int e = exp;
    while (e > 0) {
      if ((e & 1) != 0) {
        result *= base;
      }
      base *= base;
      e >>>= 1;
    }
    return result;
  }

  private boolean mayContain(int fingerprint) {
    long[] bitmap = this.fingerprintBitmap;
    return (bitmap[(fingerprint >>> 6) & (bitmap.length - 1)] & (1L << fingerprint)) != 0L;
  }

  public int get(String s) {
    int fingerprint = s.hashCode();
    if (!mayContain(fingerprint)) {
      return 0;
    }
    int index = mphf.get(s) << 1;
    return fingerprint == data[index] ? data[index + 1] : 0;
  }

  public int size() {
    return data.length >>> 1;
  }

  public float getAsFloat(String s) {
    return Float.intBitsToFloat(get(s));
  }

  /**
   * Evaluates {@code getAsFloat(prefix + suffix)} without allocating the concatenated string.
   */
  public float getAsFloat(String prefix, String suffix) {
    int fingerprint = prefix.hashCode() * pow31(suffix.length()) + suffix.hashCode();
    if (!mayContain(fingerprint)) {
      return 0f;
    }
    int index = mphf.get(prefix, suffix) << 1;
    return fingerprint == data[index] ? Float.intBitsToFloat(data[index + 1]) : 0f;
  }

  /**
   * Evaluates {@code getAsFloat(p1 + p2 + p3)} without allocating the concatenated string.
   */
  public float getAsFloat(String p1, String p2, String p3) {
    int fingerprint =
        (p1.hashCode() * pow31(p2.length()) + p2.hashCode()) * pow31(p3.length()) + p3.hashCode();
    if (!mayContain(fingerprint)) {
      return 0f;
    }
    int index = mphf.get(p1, p2, p3) << 1;
    return fingerprint == data[index] ? Float.intBitsToFloat(data[index + 1]) : 0f;
  }

  /**
   * Evaluates {@code getAsFloat(p1 + p2 + p3 + p4)} without allocating the concatenated string.
   */
  public float getAsFloat(String p1, String p2, String p3, String p4) {
    int h = p1.hashCode() * pow31(p2.length()) + p2.hashCode();
    h = h * pow31(p3.length()) + p3.hashCode();
    int fingerprint = h * pow31(p4.length()) + p4.hashCode();
    if (!mayContain(fingerprint)) {
      return 0f;
    }
    int index = mphf.get(p1, p2, p3, p4) << 1;
    return fingerprint == data[index] ? Float.intBitsToFloat(data[index + 1]) : 0f;
  }

  /**
   * Generates a LossyIntLookup from a String->Float lookup.
   */
  public static LossyIntLookup generate(FloatValueMap<String> lookup) {
    List<String> keyList = lookup.getKeyList();
    CompactMphf mphf = CompactMphf.generateStrings(keyList);
    int[] data = new int[keyList.size() * 2];
    for (String s : keyList) {
      int index = mphf.get(s) << 1;
      data[index] = s.hashCode();
      data[index + 1] = Float.floatToIntBits(lookup.get(s));
    }
    return new LossyIntLookup(mphf, data);
  }

  /**
   * Serializes this data structure to a binary file.
   */
  public void serialize(Path path) throws IOException {
    try (DataOutputStream dos = IOUtil.getDataOutputStream(path)) {
      dos.writeInt(MAGIC);
      dos.writeInt(data.length);
      for (int d : data) {
        dos.writeInt(d);
      }
      mphf.serialize(dos);
    }
  }

  /**
   * Checks if input {@link DataInputStream} contains a serialized LossyIntLookup.
   */
  public static boolean checkStream(DataInputStream dis) throws IOException {
    boolean markable = dis.markSupported();
    if (markable) {
      dis.mark(4);
    }
    byte[] fourBytes = new byte[4];
    int read = 0;
    while (read < 4) {
      int c = dis.read(fourBytes, read, 4 - read);
      if (c < 0) {
        break;
      }
      read += c;
    }
    if (markable) {
      dis.reset();
    }
    return read == 4 && Bytes.toInt(fourBytes, true) == MAGIC;
  }

  /**
   * Deserializes a LossyIntLookup structure from a {@link DataInputStream}.
   */
  public static LossyIntLookup deserialize(DataInputStream dis) throws IOException {
    int magic = dis.readInt();
    if (magic != MAGIC) {
      throw new IllegalStateException(
          String.format("Invalid LossyIntLookup magic: 0x%08x (expected 0x%08x)", magic, MAGIC));
    }
    int length = dis.readInt();
    if (length < 0 || (length & 1) != 0) {
      throw new IOException("Invalid LossyIntLookup data length: " + length);
    }
    int[] data = new int[length];
    for (int i = 0; i < data.length; i++) {
      data[i] = dis.readInt();
    }
    CompactMphf mphf = CompactMphf.deserialize(dis);
    return new LossyIntLookup(mphf, data);
  }
}
