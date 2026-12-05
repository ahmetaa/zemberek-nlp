package zemberek.core.collections;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;

/**
 * A bit vector backed by a long array
 */
public class LongBitVector {

  // maximum size for the backing long array.
  public static final long MAX_ARRAY_SIZE = (Integer.MAX_VALUE - 1) * 64L;
  private static final int MAX_WORDS = Integer.MAX_VALUE - 8;

  private final int capacityInterval;
  private long[] words;
  private long size;

  /**
   * creates an empty bit vector.
   */
  public LongBitVector() {
    this(128);
  }

  /**
   * Creates an empty bit vector with initial bit capacity of initialCapacity.
   *
   * @param initialCapacity initial
   */
  public LongBitVector(long initialCapacity) {
    this(initialCapacity, 7);
  }

  /**
   * Creates a bit vector with the bit values from words with size of size.
   *
   * @param words long values carrying bits.
   * @param size vector size.
   */
  public LongBitVector(long[] words, long size) {
    if (size < 0 || size > words.length * 64L) {
      throw new IllegalArgumentException("Cannot create vector with size:" + size);
    }
    this.size = size;
    this.words = words.clone();
    this.capacityInterval = 7;
    clearUnusedTailBits();
  }

  /**
   * creates an empty bit vector with determined initial capacity and capacity interval.
   *
   * @param initialCapacity initial bit capacity.
   * @param capacityInterval amount of long values to add when capacity is not enough.
   */
  public LongBitVector(long initialCapacity, int capacityInterval) {
    if (capacityInterval < 0) {
      throw new IllegalArgumentException(
          "Cannot create vector with capacityInterval:" + capacityInterval);
    }
    this.capacityInterval = capacityInterval;
    ensureSize(initialCapacity);
    long wordCount = ((initialCapacity + 63L) >>> 6) + capacityInterval;
    if (wordCount > MAX_WORDS || wordCount < 0) {
      throw new IllegalArgumentException("Capacity too large: " + initialCapacity);
    }
    words = new long[(int) wordCount];
    this.size = 0;
  }

  private void clearUnusedTailBits() {
    int fullWords = (int) (size >>> 6);
    int rem = (int) (size & 63L);
    if (rem != 0) {
      words[fullWords] &= (1L << rem) - 1L;
      Arrays.fill(words, fullWords + 1, words.length, 0L);
    } else {
      Arrays.fill(words, fullWords, words.length, 0L);
    }
  }

  /**
   * Used only for test purposes.
   *
   * @param bits bit string. It can contain space characters
   * @return bit vector equivalent.
   */
  static LongBitVector fromBinaryString(String bits) {
    bits = bits.replaceAll("\\s+", "");
    LongBitVector vector = new LongBitVector(bits.length());

    for (int i = 0; i < bits.length(); i++) {
      vector.addFast(bits.charAt(i) == '1');
    }
    return vector;
  }

  /**
   * Custom deserializer. It generates a LongBitVector from the stream. Method does not closes the
   * input Stream.
   *
   * @param dis input stream
   * @return a new LongBitVector loaded from the data input stream.
   */
  public static LongBitVector deserialize(DataInputStream dis) throws IOException {
    int length = dis.readInt();
    long size = dis.readLong();
    long[] words = new long[length];
    for (int i = 0; i < words.length; i++) {
      words[i] = dis.readLong();
    }
    return new LongBitVector(words, size);
  }

  /**
   * retrieves the index of the last bit in the vector with the value of bitValue.
   *
   * @param bitValue value of the bit to search.
   * @return the index of the last bit with the specified value. -1 if there is not such bit.
   */
  public long getLastBitIndex(boolean bitValue) {
    if (size == 0) {
      return -1;
    }
    int lastWord = (int) ((size - 1) >>> 6);
    int rem = (int) (size & 63L);
    long tailMask = rem == 0 ? -1L : (1L << rem) - 1L;
    long w = (bitValue ? words[lastWord] : ~words[lastWord]) & tailMask;
    if (w != 0L) {
      return (((long) lastWord) << 6) + (63 - Long.numberOfLeadingZeros(w));
    }
    for (int i = lastWord - 1; i >= 0; i--) {
      w = bitValue ? words[i] : ~words[i];
      if (w != 0L) {
        return (((long) i) << 6) + (63 - Long.numberOfLeadingZeros(w));
      }
    }
    return -1;
  }

  /**
   * Fills all bits with the value.
   *
   * @param bitValue bit value to fill.
   */
  public void fill(boolean bitValue) {
    if (size == 0 || !bitValue) {
      Arrays.fill(words, 0L);
      return;
    }
    int fullWords = (int) (size >>> 6);
    int remainder = (int) (size & 63L);
    Arrays.fill(words, 0, fullWords, -1L);
    if (remainder > 0) {
      words[fullWords] = (1L << remainder) - 1L;
      Arrays.fill(words, fullWords + 1, words.length, 0L);
    } else {
      Arrays.fill(words, fullWords, words.length, 0L);
    }
  }

  /**
   * retrieves the long array carrying the bit values.
   *
   * @return word array.
   */
  public long[] getLongArray() {
    return words.clone();
  }

  /**
   * creates a long array containing 0 bit indexes.
   *
   * @return zero bit indexes.
   */
  public long[] zeroIndexes() {
    long zeroCount = numberOfZeros();
    if (zeroCount > MAX_WORDS) {
      throw new IllegalStateException("Too many zeros to fit in array: " + zeroCount);
    }
    long[] zeroIndexes = new long[(int) zeroCount];
    if (size == 0) {
      return zeroIndexes;
    }
    int lastWord = (int) ((size - 1) >>> 6);
    int rem = (int) (size & 63L);
    int j = 0;
    for (int w = 0; w <= lastWord; w++) {
      long inv = ~words[w];
      if (w == lastWord && rem != 0) {
        inv &= (1L << rem) - 1L;
      }
      long base = ((long) w) << 6;
      while (inv != 0L) {
        zeroIndexes[j++] = base + Long.numberOfTrailingZeros(inv);
        inv &= inv - 1L;
      }
    }
    return zeroIndexes;
  }

  /**
   * creates an int array containing 0 bit indexes.
   *
   * @return zero bit indexes.
   */
  public int[] zeroIntIndexes() {
    if (size > Integer.MAX_VALUE) {
      throw new IllegalStateException("Bit indexes do not fit in an int for size: " + size);
    }
    long zeroCount = numberOfZeros();
    if (zeroCount > MAX_WORDS) {
      throw new IllegalStateException("Too many zeros to fit in array: " + zeroCount);
    }
    int[] zeroIndexes = new int[(int) zeroCount];
    if (size == 0) {
      return zeroIndexes;
    }
    int lastWord = (int) ((size - 1) >>> 6);
    int rem = (int) (size & 63L);
    int j = 0;
    for (int w = 0; w <= lastWord; w++) {
      long inv = ~words[w];
      if (w == lastWord && rem != 0) {
        inv &= (1L << rem) - 1L;
      }
      int base = w << 6;
      while (inv != 0L) {
        zeroIndexes[j++] = base + Long.numberOfTrailingZeros(inv);
        inv &= inv - 1L;
      }
    }
    return zeroIndexes;
  }

  private void ensureSize(long _size) {
    if (_size < 0 || _size > MAX_ARRAY_SIZE) {
      throw new IllegalArgumentException("Cannot create vector with size:" + _size);
    }
  }

  /**
   * vector size.
   *
   * @return size
   */
  public long size() {
    return size;
  }

  /**
   * appends a bit to the vector. it expands the vector capacity if there is no space left.
   *
   * @param b bit value
   */
  public void add(boolean b) {
    growTo(size + 1);
    if (b) {
      set(size);
    } else {
      clear(size);
    }
    size++;
  }

  /**
   * appends a bit to the vector. it does not expand the vector capacity if there is no space left.
   * So user must be sure there is space left in the vector before calling this method.
   *
   * @param b bit value.
   */
  public void addFast(boolean b) {
    if (b) {
      set(size);
    } else {
      clear(size);
    }
    size++;
  }

  public long getLong(long start, int bitAmount) {
    if (bitAmount <= 0 || bitAmount > 64) {
      throw new IllegalArgumentException(
          "Bit amount cannot be negative, zero, or larger than 64:" + bitAmount);
    }
    final int startInd = (int) (start >>> 6);
    final int endInd = (int) ((start + bitAmount - 1) >>> 6);
    final int startMod = (int) (start & 63L);
    final long cutMask = -1L >>> (64 - bitAmount);
    if (startInd == endInd) {
      return (words[startInd] >>> startMod) & cutMask;
    } else {
      long first = words[startInd] >>> startMod;
      long second = words[endInd] << (64 - startMod);
      return (first | second) & cutMask;
    }
  }

  public void add(int a, int bitLength) {
    if (bitLength < 0 || bitLength > 32) {
      throw new IllegalArgumentException(
          "Bit length cannot be negative or larger than 32:" + bitLength);
    }
    add(a & 0xFFFF_FFFFL, bitLength);
  }

  public void add(int amount, boolean bit) {
    if (amount < 0) {
      throw new IllegalArgumentException("Amount cannot be negative:" + amount);
    }
    if (amount == 0) {
      return;
    }
    long endSize = size + amount;
    growTo(endSize);
    int startWord = (int) (size >>> 6);
    int startBit = (int) (size & 63L);
    int endWord = (int) ((endSize - 1) >>> 6);
    int endRem = (int) (endSize & 63L);
    long endMask = endRem == 0 ? -1L : (1L << endRem) - 1L;

    if (startWord == endWord) {
      long rangeMask = ((-1L << startBit) & endMask);
      if (bit) {
        words[startWord] |= rangeMask;
      } else {
        words[startWord] &= ~rangeMask;
      }
    } else {
      long firstMask = -1L << startBit;
      if (bit) {
        words[startWord] |= firstMask;
        Arrays.fill(words, startWord + 1, endWord, -1L);
        words[endWord] |= endMask;
      } else {
        words[startWord] &= ~firstMask;
        Arrays.fill(words, startWord + 1, endWord, 0L);
        words[endWord] &= ~endMask;
      }
    }
    size = endSize;
  }

  public void add(long a, int bitLength) {
    if (bitLength < 0 || bitLength > 64) {
      throw new IllegalArgumentException(
          "Bit length cannot be negative or larger than 64:" + bitLength);
    }
    if (bitLength == 0) {
      return;
    }
    growTo(size + bitLength);
    long bitMask = -1L >>> (64 - bitLength);
    long masked = a & bitMask;
    int wordIdx = (int) (size >>> 6);
    int bitIdx = (int) (size & 63L);
    words[wordIdx] = (words[wordIdx] & ~(bitMask << bitIdx)) | (masked << bitIdx);
    int spill = bitIdx + bitLength - 64;
    if (spill > 0) {
      long spillMask = (1L << spill) - 1L;
      words[wordIdx + 1] = (words[wordIdx + 1] & ~spillMask) | (masked >>> (64 - bitIdx));
    }
    size += bitLength;
  }

  public long numberOfOnes() {
    long count = 0;
    int fullWords = (int) (size >>> 6);
    int remainder = (int) (size & 63L);
    for (int i = 0; i < fullWords && i < words.length; i++) {
      count += Long.bitCount(words[i]);
    }
    if (remainder > 0 && fullWords < words.length) {
      long mask = (1L << remainder) - 1L;
      count += Long.bitCount(words[fullWords] & mask);
    }
    return count;
  }

  public long numberOfZeros() {
    return size - numberOfOnes();
  }

  /**
   * makes sure the backing array can hold newSize bits, expanding it if necessary.
   *
   * @param newSize required bit capacity.
   */
  private void growTo(long newSize) {
    if (newSize <= ((long) words.length) << 6) {
      return;
    }
    long requiredWords = (newSize + 63L) >>> 6;
    long doubled = (long) words.length << 1;
    long targetWords = Math.max(requiredWords + capacityInterval, doubled);
    targetWords = Math.min(targetWords, MAX_WORDS);
    if (requiredWords > targetWords) {
      throw new IllegalStateException("Vector too large to expand to size: " + newSize);
    }
    words = Arrays.copyOf(words, (int) targetWords);
  }

  /**
   * checks if there is enough free space for bitAmount of space in the vector. if not, it extends
   * capacity.
   *
   * @param bitAmount amount of bits to check.
   */
  public void checkAndEnsureCapacity(int bitAmount) {
    growTo(size + bitAmount);
  }

  /**
   * returns the n.th bit value.This is an unsafe method. it does not check argument limits so it
   * can throw an ArrayIndexOutOfBound exception if n is equal or larger than size value or smaller
   * than zero.
   *
   * @param n bit index.
   * @return bit value.
   */
  public boolean get(long n) {
    return (words[(int) (n >> 6)] & (1L << n)) != 0L;
  }

  /**
   * eliminates the long values that do not carry actual bits.
   */
  void compress() {
    int targetLen = (int) ((size + 63L) >>> 6);
    if (targetLen == words.length) {
      return;
    }
    words = Arrays.copyOf(words, targetLen);
  }

  /**
   * sets the n.th bit. This is an unsafe method. it does not check argument limits so it can throw
   * an ArrayIndexOutOfBound exception if n is equal or larger than size value or smaller than
   * zero.
   *
   * @param n bit index
   */
  public void set(long n) {
    words[(int) (n >> 6)] |= (1L << n);
  }

  /**
   * sets the bit indexes from the an array .This is an unsafe method. it does not check argument
   * limits so it can throw an ArrayIndexOutOfBound exception if one of the value is equal or larger
   * than size value or smaller than zero.
   *
   * @param n bit index array
   */
  public void set(long[] n) {
    for (long l : n) {
      words[(int) (l >> 6)] |= (1L << l);
    }
  }

  /**
   * resets the n.th bit. This is an unsafe method. it does not check argument limits so it can
   * throw an ArrayIndexOutOfBound exception if n is equal or larger than size value or smaller than
   * zero.
   *
   * @param n bit index
   */
  public void clear(long n) {
    words[(int) (n >> 6)] &= ~(1L << n);
  }

  /**
   * resets the bit indexes from the an array .This is an unsafe method. it does not check argument
   * limits so it can throw an ArrayIndexOutOfBound exception if one of the value is equal or larger
   * than size value or smaller than zero.
   *
   * @param n bit index array
   */
  public void clear(long[] n) {
    for (long l : n) {
      words[(int) (l >> 6)] &= ~(1L << l);
    }
  }

  /**
   * Custom serializer. Method does not closes the output stream.
   *
   * @param dos data output stream to write.
   */
  public void serialize(DataOutputStream dos) throws IOException {
    dos.writeInt(words.length);
    dos.writeLong(size);
    for (long word : words) {
      dos.writeLong(word);
    }
  }
}
