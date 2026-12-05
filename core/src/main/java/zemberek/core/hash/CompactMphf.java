package zemberek.core.hash;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.Objects;

/**
 * Minimal Perfect Hash Function ({@link Mphf}) based on the Compress-Hash-Displace (CHD) scheme
 * with single-pass 64-bit algebraic signatures and division-free range reduction.
 *
 * <h3>Design Overview</h3>
 * <ul>
 *   <li><b>Single-pass 64-bit signature ({@code hash64}):</b> Variable-length keys ({@code String},
 *       multi-part {@code String}s, {@code int[]} n-grams) are scanned <i>once</i> with a 4-way
 *       unrolled polynomial hash over {@code Z_{2^64}}, length-mixed, and avalanched via SplitMix64
 *       into {@code (h0, h1)}. Bucket mapping and seed displacement then run purely in registers
 *       without ever re-scanning the key.
 *   <li><b>Zero-allocation multi-part queries:</b> Because polynomial hashing satisfies
 *       {@code poly(A || B) = poly(A) * P^|B| + poly(B) (mod 2^64)}, {@link #get(String, String, String)}
 *       produces the exact same 64-bit signature as {@code get(p1 + p2 + p3)} without allocating a
 *       concatenated {@code String}.
 *   <li><b>Division-free range reduction:</b> Replaces integer {@code %} ({@code idiv}) with
 *       Lemire's fixed-point multiplication {@code ((hash & 0xFFFFFFFFL) * range) >>> 32}.
 *   <li><b>Zero-object CSR builder:</b> Groups keys into Compressed Sparse Row ({@code int[]})
 *       arrays, orders buckets largest-first via {@code O(B)} counting sort, and extracts unassigned
 *       slots word-at-a-time via {@link Long#numberOfTrailingZeros(long)}. At the default load of
 *       {@code 3.0} keys/bucket, ~98.6% of lookups resolve at level 0 in ~3.17 bits/key.
 * </ul>
 *
 * <p>Instances are immutable and thread-safe for concurrent lookups.
 */
public final class CompactMphf implements Mphf {

  public static final int MAGIC = 0x5A4D5048; // ASCII "ZMPH"
  public static final int FORMAT_VERSION = 1;
  public static final double DEFAULT_KEYS_PER_BUCKET = 3.0;

  private static final int MAX_SEED = 255;
  private static final int MAX_LEVELS = 64;
  private static final int IO_BUFFER_BYTES = 1 << 16;

  // Odd 64-bit polynomial base (golden-ratio odd constant) and small powers for 4-way unrolling.
  private static final long P1 = 0x9E3779B97F4A7C15L;
  private static final long P2 = P1 * P1;
  private static final long P3 = P2 * P1;
  private static final long P4 = P2 * P2;
  // Distinguishes keys that share leading zero code units (e.g. "\0a" vs "a").
  private static final long LEN_MIX = 0x517CC1B727220A95L;
  private static final long[] POW_P = new long[512];

  static {
    POW_P[0] = 1L;
    for (int i = 1; i < POW_P.length; i++) {
      POW_P[i] = POW_P[i - 1] * P1;
    }
  }

  private final Level[] levels;

  private CompactMphf(Level[] levels) {
    this.levels = levels;
  }

  /**
   * One cascade level of the MPHF.
   *
   * <p>Level 0 maps keys directly into {@code [0, N)} ({@code remap == null}). Spilled levels
   * ({@code i >= 1}) map the {@code keyAmount} unresolved keys into {@code [0, keyAmount)}, and
   * {@code remap[slot]} translates that local slot back to one of the global {@code [0, N)} slots
   * left vacant by all preceding levels.
   */
  private static final class Level {
    final int keyAmount;
    final int bucketAmount;
    final int levelSalt;
    final byte[] seeds;
    final int[] remap;

    Level(int keyAmount, int bucketAmount, int levelSalt, byte[] seeds, int[] remap) {
      this.keyAmount = keyAmount;
      this.bucketAmount = bucketAmount;
      this.levelSalt = levelSalt;
      this.seeds = seeds;
      this.remap = remap;
    }
  }

  // =========================================================================
  // Generation Factories
  // =========================================================================

  public static CompactMphf generate(IntHashKeyProvider provider) {
    return generate(provider, DEFAULT_KEYS_PER_BUCKET);
  }

  public static CompactMphf generate(IntHashKeyProvider provider, double keysPerBucket) {
    int n = provider.keyAmount();
    long[] signatures = new long[n];
    for (int i = 0; i < n; i++) {
      signatures[i] = hash64(provider.getKey(i));
    }
    return buildFromSignatures(signatures, keysPerBucket);
  }

  public static CompactMphf generate(File binaryKeyFile) throws IOException {
    return generate(new ByteGramProvider(binaryKeyFile));
  }

  /** Generates a {@link CompactMphf} directly from strings without allocating {@code int[]} keys. */
  public static CompactMphf generateStrings(Collection<String> keys) {
    return generateStrings(keys, DEFAULT_KEYS_PER_BUCKET);
  }

  public static CompactMphf generateStrings(Collection<String> keys, double keysPerBucket) {
    long[] signatures = new long[keys.size()];
    int i = 0;
    for (String key : keys) {
      signatures[i++] = hash64(key);
    }
    return buildFromSignatures(signatures, keysPerBucket);
  }

  /** Generates a {@link CompactMphf} over distinct 64-bit primitive keys (e.g. feature hashes). */
  public static CompactMphf generateLongs(long[] keys) {
    return generateLongs(keys, 0, keys.length, DEFAULT_KEYS_PER_BUCKET);
  }

  public static CompactMphf generateLongs(
      long[] keys, int offset, int length, double keysPerBucket) {
    Objects.checkFromIndexSize(offset, length, keys.length);
    long[] signatures = new long[length];
    for (int i = 0; i < length; i++) {
      signatures[i] = hash64Key(keys[offset + i]);
    }
    return buildFromSignatures(signatures, keysPerBucket);
  }

  // =========================================================================
  // 64-Bit Associative Polynomial & Mixing Functions
  // =========================================================================

  /** Returns {@code P1^exp (mod 2^64)}, using a precomputed table for common string lengths. */
  private static long powP(int exp) {
    if (exp < POW_P.length) {
      return POW_P[exp];
    }
    long base = P1;
    long result = 1L;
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

  private static long polyString(String s) {
    int n = s.length();
    long h = 0L;
    int i = 0;
    int limit = n - 3;
    for (; i < limit; i += 4) {
      long block = (s.charAt(i) * P3 + s.charAt(i + 1) * P2)
          + (s.charAt(i + 2) * P1 + s.charAt(i + 3));
      h = h * P4 + block;
    }
    for (; i < n; i++) {
      h = h * P1 + s.charAt(i);
    }
    return h;
  }

  private static long appendPart(long polyPrefix, String nextPart) {
    return polyPrefix * powP(nextPart.length()) + polyString(nextPart);
  }

  private static long finalizePoly(long poly, int length) {
    return mix64(poly ^ (length * LEN_MIX));
  }

  /** Computes the 64-bit signature of {@code s}; matches {@link #hash64(int[])} on UTF-16 code units. */
  public static long hash64(String s) {
    return finalizePoly(polyString(s), s.length());
  }

  /** Computes {@code hash64(p1 + p2)} without allocating the concatenated string. */
  public static long hash64(String p1, String p2) {
    return finalizePoly(appendPart(polyString(p1), p2), p1.length() + p2.length());
  }

  /** Computes {@code hash64(p1 + p2 + p3)} without allocating the concatenated string. */
  public static long hash64(String p1, String p2, String p3) {
    long poly = appendPart(appendPart(polyString(p1), p2), p3);
    return finalizePoly(poly, p1.length() + p2.length() + p3.length());
  }

  /** Computes {@code hash64(p1 + p2 + p3 + p4)} without allocating the concatenated string. */
  public static long hash64(String p1, String p2, String p3, String p4) {
    long poly = appendPart(appendPart(appendPart(polyString(p1), p2), p3), p4);
    return finalizePoly(poly, p1.length() + p2.length() + p3.length() + p4.length());
  }

  public static long hash64(int[] key) {
    return hash64(key, 0, key.length);
  }

  public static long hash64(int[] key, int begin, int end) {
    Objects.checkFromToIndex(begin, end, key.length);
    long h = 0L;
    int i = begin;
    int limit = end - 3;
    for (; i < limit; i += 4) {
      long block = ((key[i] & 0xFFFF_FFFFL) * P3 + (key[i + 1] & 0xFFFF_FFFFL) * P2)
          + ((key[i + 2] & 0xFFFF_FFFFL) * P1 + (key[i + 3] & 0xFFFF_FFFFL));
      h = h * P4 + block;
    }
    for (; i < end; i++) {
      h = h * P1 + (key[i] & 0xFFFF_FFFFL);
    }
    return finalizePoly(h, end - begin);
  }

  public static long hash64(int k0, int k1) {
    long h = (k0 & 0xFFFF_FFFFL) * P1 + (k1 & 0xFFFF_FFFFL);
    return finalizePoly(h, 2);
  }

  public static long hash64(int k0, int k1, int k2) {
    long h = (k0 & 0xFFFF_FFFFL) * P2 + (k1 & 0xFFFF_FFFFL) * P1 + (k2 & 0xFFFF_FFFFL);
    return finalizePoly(h, 3);
  }

  /** Computes the 64-bit signature of a raw 64-bit key (for {@link #generateLongs} / {@link #get(long)}). */
  public static long hash64Key(long key) {
    return mix64(key ^ LEN_MIX);
  }

  /** Stafford Mix13 (SplitMix64) bijection for 64-bit avalanche. */
  static long mix64(long z) {
    z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
    z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
    return z ^ (z >>> 31);
  }

  /** MurmurHash3 32-bit finalizer bijection; turns each seed step into an independent hash trial. */
  private static int mix32(int x) {
    x ^= x >>> 16;
    x *= 0x85EBCA6B;
    x ^= x >>> 13;
    x *= 0xC2B2AE35;
    return x ^ (x >>> 16);
  }

  /**
   * Lemire's division-free mapping of an unsigned 32-bit {@code hash} into {@code [0, range)} via
   * {@code floor((hash * range) / 2^32)}.
   */
  private static int fastRange(int hash, int range) {
    return (int) (((hash & 0xFFFF_FFFFL) * (range & 0xFFFF_FFFFL)) >>> 32);
  }

  private static int levelSalt(int levelIdx) {
    return levelIdx == 0 ? 0 : mix32(0x9E3779B9 * (levelIdx + 1));
  }

  private static int bucketIndex(int h0, int salt, int bucketCount) {
    return fastRange(salt == 0 ? h0 : mix32(h0 ^ salt), bucketCount);
  }

  private static int projectSlot(int h0, int h1, int seed, int salt, int keyAmount) {
    return fastRange(mix32(h0 + seed * h1 + salt), keyAmount);
  }

  // =========================================================================
  // Lookups
  // =========================================================================

  /**
   * Evaluates the MPHF directly from a precomputed 64-bit signature (see {@link #hash64}),
   * allowing callers to share a single key scan between MPHF indexing and fingerprint verification.
   */
  public int getFromSignature(long signature) {
    if (levels.length == 0) {
      throw new IllegalStateException("Cannot query an empty CompactMphf.");
    }
    int h0 = (int) signature;
    // Force h1 odd so gcd(h1, 2^32) == 1: h0 + seed * h1 visits 255 distinct states for seed 1..255.
    int h1 = ((int) (signature >>> 32)) | 1;

    // Unrolled fast path for level 0 (~98.6% of lookups resolve here with salt == 0).
    Level l0 = levels[0];
    int s0 = l0.seeds[fastRange(h0, l0.bucketAmount)] & 0xFF;
    if (s0 != 0) {
      return fastRange(mix32(h0 + s0 * h1), l0.keyAmount);
    }
    for (int i = 1; i < levels.length; i++) {
      Level li = levels[i];
      int s = li.seeds[fastRange(mix32(h0 ^ li.levelSalt), li.bucketAmount)] & 0xFF;
      if (s != 0) {
        return li.remap[projectSlot(h0, h1, s, li.levelSalt, li.keyAmount)];
      }
    }
    throw new IllegalStateException("Corrupted CompactMphf state: no seed resolved key.");
  }

  /** Evaluates the MPHF for a 64-bit primitive key indexed via {@link #generateLongs}. */
  public int get(long key) {
    return getFromSignature(hash64Key(key));
  }

  @Override
  public int get(String key) {
    return getFromSignature(hash64(key));
  }

  /**
   * {@inheritDoc}
   *
   * <p>Note: {@code CompactMphf} uses its own 64-bit signature rather than a 32-bit FNV initialHash,
   * so {@code initialHash} is ignored. Prefer {@link #get(String)} or {@link #getFromSignature(long)}.
   */
  @Override
  public int get(String key, int initialHash) {
    return getFromSignature(hash64(key));
  }

  @Override
  public int get(String p1, String p2) {
    return getFromSignature(hash64(p1, p2));
  }

  @Override
  public int get(String p1, String p2, String p3) {
    return getFromSignature(hash64(p1, p2, p3));
  }

  @Override
  public int get(String p1, String p2, String p3, String p4) {
    return getFromSignature(hash64(p1, p2, p3, p4));
  }

  @Override
  public int get(int[] key) {
    return getFromSignature(hash64(key, 0, key.length));
  }

  @Override
  public int get(int[] key, int initialHash) {
    return getFromSignature(hash64(key, 0, key.length));
  }

  @Override
  public int get(int[] ngram, int begin, int end, int initialHash) {
    return getFromSignature(hash64(ngram, begin, end));
  }

  @Override
  public int get(int k0, int k1, int initialHash) {
    return getFromSignature(hash64(k0, k1));
  }

  @Override
  public int get(int k0, int k1, int k2, int initialHash) {
    return getFromSignature(hash64(k0, k1, k2));
  }

  // =========================================================================
  // Metadata & Binary Serialization
  // =========================================================================

  @Override
  public int size() {
    return levels.length == 0 ? 0 : levels[0].keyAmount;
  }

  public int getLevelCount() {
    return levels.length;
  }

  /** Memory footprint in bytes using the same array-header accounting as {@link MultiLevelMphf}. */
  public long totalBytesUsed() {
    long result = 12L;
    for (Level level : levels) {
      result += 12L + level.seeds.length;
      if (level.remap != null) {
        result += 12L + (long) level.remap.length * Integer.BYTES;
      }
    }
    return result;
  }

  @Override
  public double averageBitsPerKey() {
    int sz = size();
    return sz == 0 ? 0.0 : (totalBytesUsed() * 8.0) / sz;
  }

  @Override
  public void serialize(File file) throws IOException {
    serialize(file.toPath());
  }

  public void serialize(Path path) throws IOException {
    try (OutputStream os = new BufferedOutputStream(Files.newOutputStream(path), IO_BUFFER_BYTES)) {
      serialize(os);
    }
  }

  /**
   * Binary layout (big-endian):
   * <pre>
   *   int32  MAGIC ("ZMPH" = 0x5A4D5048)
   *   int32  FORMAT_VERSION (1)
   *   int32  levelCount
   *   repeat levelCount times (for level i = 0 .. levelCount - 1):
   *     int32  keyAmount
   *     int32  bucketAmount
   *     int32  levelSalt
   *     byte[bucketAmount]  seeds (0 = spilled to next level, 1..255 = winning displacement seed)
   *     int32[keyAmount]    remap (present iff i > 0)
   * </pre>
   */
  @Override
  public void serialize(OutputStream os) throws IOException {
    DataOutputStream dos = (os instanceof DataOutputStream d) ? d : new DataOutputStream(os);
    dos.writeInt(MAGIC);
    dos.writeInt(FORMAT_VERSION);
    dos.writeInt(levels.length);
    for (int i = 0; i < levels.length; i++) {
      Level level = levels[i];
      dos.writeInt(level.keyAmount);
      dos.writeInt(level.bucketAmount);
      dos.writeInt(level.levelSalt);
      dos.write(level.seeds);
      if (i > 0) {
        for (int idx : level.remap) {
          dos.writeInt(idx);
        }
      }
    }
    dos.flush();
  }

  public static CompactMphf deserialize(File file) throws IOException {
    return deserialize(file.toPath());
  }

  public static CompactMphf deserialize(Path path) throws IOException {
    try (DataInputStream dis =
        new DataInputStream(new BufferedInputStream(Files.newInputStream(path), IO_BUFFER_BYTES))) {
      return deserialize(dis);
    }
  }

  public static CompactMphf deserialize(File file, long skip) throws IOException {
    return deserialize(file.toPath(), skip);
  }

  public static CompactMphf deserialize(Path path, long skip) throws IOException {
    try (InputStream in = new BufferedInputStream(Files.newInputStream(path), IO_BUFFER_BYTES)) {
      long remaining = skip;
      while (remaining > 0) {
        long skipped = in.skip(remaining);
        if (skipped <= 0) {
          throw new IOException("Cannot skip " + skip + " bytes from stream.");
        }
        remaining -= skipped;
      }
      return deserialize(new DataInputStream(in));
    }
  }

  public static CompactMphf deserialize(DataInputStream dis) throws IOException {
    int magic = dis.readInt();
    if (magic != MAGIC) {
      throw new IOException("Invalid CompactMphf magic: 0x" + Integer.toHexString(magic));
    }
    int version = dis.readInt();
    if (version != FORMAT_VERSION) {
      throw new IOException("Unsupported CompactMphf format version: " + version);
    }
    int levelCount = dis.readInt();
    if (levelCount < 0 || levelCount > MAX_LEVELS) {
      throw new IOException("Invalid CompactMphf level count: " + levelCount);
    }
    Level[] levels = new Level[levelCount];
    for (int i = 0; i < levelCount; i++) {
      int keyAmount = dis.readInt();
      int bucketAmount = dis.readInt();
      int salt = dis.readInt();
      if (keyAmount <= 0 || bucketAmount <= 0 || (i > 0 && keyAmount >= levels[i - 1].keyAmount)) {
        throw new IOException(
            "Invalid CompactMphf level dimensions: keys=" + keyAmount + ", buckets=" + bucketAmount);
      }
      byte[] seeds = new byte[bucketAmount];
      dis.readFully(seeds);
      int[] remap = null;
      if (i > 0) {
        int totalKeys = levels[0].keyAmount;
        remap = new int[keyAmount];
        for (int j = 0; j < keyAmount; j++) {
          int globalSlot = dis.readInt();
          if (globalSlot < 0 || globalSlot >= totalKeys) {
            throw new IOException(
                "Invalid CompactMphf remap slot " + globalSlot + " for size " + totalKeys);
          }
          remap[j] = globalSlot;
        }
      }
      levels[i] = new Level(keyAmount, bucketAmount, salt, seeds, remap);
    }
    return new CompactMphf(levels);
  }

  // =========================================================================
  // CSR Bucket Builder & CHD Displacement Solver
  // =========================================================================

  private static CompactMphf buildFromSignatures(long[] allSigs, double initialKeysPerBucket) {
    if (initialKeysPerBucket <= 0.0 || Double.isNaN(initialKeysPerBucket)) {
      throw new IllegalArgumentException("keysPerBucket must be positive: " + initialKeysPerBucket);
    }
    int totalKeys = allSigs.length;
    if (totalKeys == 0) {
      return new CompactMphf(new Level[0]);
    }

    Level[] built = new Level[8];
    int levelCount = 0;

    int[] activeIndices = new int[totalKeys];
    for (int i = 0; i < totalKeys; i++) {
      activeIndices[i] = i;
    }

    double keysPerBucket = initialKeysPerBucket;
    int[] currentRemap = null;

    while (true) {
      if (levelCount >= MAX_LEVELS) {
        throw new IllegalArgumentException(
            "Exceeded maximum MPHF levels (" + MAX_LEVELS + "); input likely contains duplicate keys.");
      }
      int n = activeIndices.length;
      int salt = levelSalt(levelCount);
      int bucketCount = Math.max(1, (int) (n / keysPerBucket) + 1);

      // 1. Count active keys per bucket and build CSR row offsets.
      int[] bucketSizes = new int[bucketCount];
      for (int idx : activeIndices) {
        bucketSizes[bucketIndex((int) allSigs[idx], salt, bucketCount)]++;
      }

      int maxBucketSize = 0;
      int[] bucketOffsets = new int[bucketCount + 1];
      for (int b = 0; b < bucketCount; b++) {
        int sz = bucketSizes[b];
        if (sz > maxBucketSize) {
          maxBucketSize = sz;
        }
        bucketOffsets[b + 1] = bucketOffsets[b] + sz;
      }

      int[] writePos = bucketOffsets.clone();
      int[] csrKeys = new int[n];
      for (int idx : activeIndices) {
        csrKeys[writePos[bucketIndex((int) allSigs[idx], salt, bucketCount)]++] = idx;
      }

      // 2. Order non-empty buckets largest-first via counting sort so constrained buckets claim slots first.
      int[] sortedBuckets = sortNonEmptyBucketsDescending(bucketSizes, maxBucketSize);

      // 3. Greedily assign each bucket an 8-bit seed (1..255); seed 0 marks spill to next level.
      long[] occupied = new long[(n + 63) >>> 6];
      byte[] seeds = new byte[bucketCount];
      Arrays.fill(seeds, (byte) 1); // Empty buckets keep non-zero seed 1 so they never spill.
      int[] trialSlots = new int[maxBucketSize];
      int[] failedKeys = new int[Math.max(16, n >>> 5)];
      int failedCount = 0;

      for (int b : sortedBuckets) {
        int start = bucketOffsets[b];
        int sz = bucketSizes[b];
        if (sz > 1) {
          checkNoDuplicateSignatures(allSigs, csrKeys, start, sz);
        }

        int seed = findDisplacingSeed(allSigs, csrKeys, start, sz, salt, n, occupied, trialSlots);
        seeds[b] = (byte) seed;
        if (seed == 0) {
          if (failedCount + sz > failedKeys.length) {
            failedKeys = Arrays.copyOf(failedKeys, Math.max(failedKeys.length * 2, failedCount + sz));
          }
          System.arraycopy(csrKeys, start, failedKeys, failedCount, sz);
          failedCount += sz;
        }
      }

      if (levelCount == built.length) {
        built = Arrays.copyOf(built, built.length * 2);
      }
      built[levelCount++] = new Level(n, bucketCount, salt, seeds, currentRemap);

      if (failedCount == 0) {
        break;
      }

      if (failedCount == n && keysPerBucket <= 1.0) {
        verifyGloballyUniqueSignatures(allSigs, activeIndices);
      }
      currentRemap = extractUnassignedSlots(occupied, n, failedCount, currentRemap);
      activeIndices = Arrays.copyOf(failedKeys, failedCount);
      keysPerBucket = keysPerBucket > 1.0 ? Math.max(1.0, keysPerBucket - 1.0) : keysPerBucket * 0.5;
    }

    return new CompactMphf(Arrays.copyOf(built, levelCount));
  }

  private static int[] sortNonEmptyBucketsDescending(int[] bucketSizes, int maxBucketSize) {
    int[] sizeCounts = new int[maxBucketSize + 1];
    int nonEmptyCount = 0;
    for (int sz : bucketSizes) {
      if (sz > 0) {
        sizeCounts[sz]++;
        nonEmptyCount++;
      }
    }
    int[] sizeHeads = new int[maxBucketSize + 1];
    int running = 0;
    for (int sz = maxBucketSize; sz >= 1; sz--) {
      sizeHeads[sz] = running;
      running += sizeCounts[sz];
    }
    int[] sortedBuckets = new int[nonEmptyCount];
    for (int b = 0; b < bucketSizes.length; b++) {
      int sz = bucketSizes[b];
      if (sz > 0) {
        sortedBuckets[sizeHeads[sz]++] = b;
      }
    }
    return sortedBuckets;
  }

  private static int findDisplacingSeed(
      long[] allSigs,
      int[] csrKeys,
      int start,
      int sz,
      int salt,
      int keyAmount,
      long[] occupied,
      int[] trialSlots) {
    nextSeed:
    for (int seed = 1; seed <= MAX_SEED; seed++) {
      for (int k = 0; k < sz; k++) {
        long sig = allSigs[csrKeys[start + k]];
        int h0 = (int) sig;
        int h1 = ((int) (sig >>> 32)) | 1;
        int slot = projectSlot(h0, h1, seed, salt, keyAmount);
        if ((occupied[slot >>> 6] & (1L << slot)) != 0L) {
          continue nextSeed;
        }
        for (int prev = 0; prev < k; prev++) {
          if (trialSlots[prev] == slot) {
            continue nextSeed;
          }
        }
        trialSlots[k] = slot;
      }
      for (int k = 0; k < sz; k++) {
        int slot = trialSlots[k];
        occupied[slot >>> 6] |= (1L << slot);
      }
      return seed;
    }
    return 0;
  }

  private static void checkNoDuplicateSignatures(
      long[] allSigs, int[] csrKeys, int start, int sz) {
    for (int i = 0; i < sz; i++) {
      long si = allSigs[csrKeys[start + i]];
      for (int j = i + 1; j < sz; j++) {
        if (si == allSigs[csrKeys[start + j]]) {
          throw new IllegalArgumentException(
              "Duplicate key (or 64-bit hash collision) at indices "
                  + csrKeys[start + i] + " and " + csrKeys[start + j]);
        }
      }
    }
  }

  private static void verifyGloballyUniqueSignatures(long[] allSigs, int[] activeIndices) {
    long[] copy = new long[activeIndices.length];
    for (int i = 0; i < activeIndices.length; i++) {
      copy[i] = allSigs[activeIndices[i]];
    }
    Arrays.sort(copy);
    for (int i = 1; i < copy.length; i++) {
      if (copy[i] == copy[i - 1]) {
        throw new IllegalArgumentException("Duplicate key detected during CompactMphf generation.");
      }
    }
  }

  private static int[] extractUnassignedSlots(
      long[] occupied, int n, int failedCount, int[] prevRemap) {
    int[] unassigned = new int[failedCount];
    int p = 0;
    int lastWord = occupied.length - 1;
    int remBits = n & 63;

    for (int w = 0; w <= lastWord; w++) {
      long inv = ~occupied[w];
      if (w == lastWord && remBits != 0) {
        inv &= (1L << remBits) - 1L;
      }
      int base = w << 6;
      while (inv != 0L) {
        int slot = base + Long.numberOfTrailingZeros(inv);
        unassigned[p++] = prevRemap == null ? slot : prevRemap[slot];
        inv &= inv - 1L;
      }
    }
    if (p != failedCount) {
      throw new IllegalStateException("Expected " + failedCount + " unassigned slots, got " + p);
    }
    return unassigned;
  }
}
