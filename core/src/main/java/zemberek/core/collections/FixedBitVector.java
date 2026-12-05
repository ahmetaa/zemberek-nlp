package zemberek.core.collections;

/**
 * A fixed size bit vector. Size can be maximum 2^31-1
 */
public class FixedBitVector {

  public final int length;
  private final int[] words;

  public FixedBitVector(int length) {
    if (length < 0) {
      throw new IllegalArgumentException("Length cannot be negative. But it is:" + length);
    }
    this.length = length;
    int wordCount = (int) (((long) length + 31) >>> 5);
    words = new int[wordCount];
  }

  /**
   * Used only for test purposes.
   *
   * @param bits bit string. It can contain space characters
   * @return bit vector equivalent.
   */
  static FixedBitVector fromBinaryString(String bits) {
    bits = bits.replaceAll("\\s+", "");
    FixedBitVector vector = new FixedBitVector(bits.length());

    for (int i = 0; i < bits.length(); i++) {
      if (bits.charAt(i) == '1') {
        vector.set(i);
      } else {
        vector.clear(i);
      }
    }
    return vector;
  }

  public boolean get(int n) {
    return (words[n >> 5] & (1 << n)) != 0;
  }

  public boolean safeGet(int n) {
    check(n);
    return get(n);
  }

  private void check(int n) {
    if (n < 0 || n >= length) {
      throw new IllegalArgumentException(
          "Value must be between 0 and " + length + ". But it is " + n);
    }
  }

  public void set(int n) {
    words[n >> 5] |= (1 << n);
  }

  public void safeSet(int n) {
    check(n);
    set(n);
  }

  public void clear(int n) {
    words[n >> 5] &= ~(1 << n);
  }

  public void safeClear(int n) {
    check(n);
    clear(n);
  }

  public int numberOfOnes() {
    int count = 0;
    final int fullWords = length >>> 5;
    final int remainder = length & 31;
    for (int i = 0; i < fullWords; i++) {
      count += Integer.bitCount(words[i]);
    }
    if (remainder > 0) {
      count += Integer.bitCount(words[fullWords] & ((1 << remainder) - 1));
    }
    return count;
  }

  private void checkSameLength(FixedBitVector other) {
    if (other == null) {
      throw new IllegalArgumentException("Other vector cannot be null.");
    }
    if (other.length != length) {
      throw new IllegalArgumentException(
          "Vector lengths must be equal. This: " + length + " other: " + other.length);
    }
  }

  public int numberOfNewOneBitCount(FixedBitVector other) {
    checkSameLength(other);
    final int[] w1 = this.words;
    final int[] w2 = other.words;
    final int fullWords = length >>> 5;
    final int remainder = length & 31;
    int total = 0;
    for (int i = 0; i < fullWords; i++) {
      total += Integer.bitCount(~w1[i] & w2[i]);
    }
    if (remainder > 0) {
      total += Integer.bitCount((~w1[fullWords] & w2[fullWords]) & ((1 << remainder) - 1));
    }
    return total;
  }

  public int differentBitCount(FixedBitVector other) {
    checkSameLength(other);
    final int[] w1 = this.words;
    final int[] w2 = other.words;
    final int fullWords = length >>> 5;
    final int remainder = length & 31;
    int total = 0;
    for (int i = 0; i < fullWords; i++) {
      total += Integer.bitCount(w1[i] ^ w2[i]);
    }
    if (remainder > 0) {
      total += Integer.bitCount((w1[fullWords] ^ w2[fullWords]) & ((1 << remainder) - 1));
    }
    return total;
  }

  /**
   * @return number of zeroes
   */
  public int numberOfZeroes() {
    return length - numberOfOnes();
  }

  /**
   * @return an array containing 0 bit indexes.
   */
  public int[] zeroIndexes() {
    int[] zeroIndexes = new int[numberOfZeroes()];
    final int lastWord = words.length - 1;
    final int remainder = length & 31;
    int j = 0;
    for (int w = 0; w <= lastWord; w++) {
      int inv = ~words[w];
      if (w == lastWord && remainder != 0) {
        inv &= (1 << remainder) - 1;
      }
      int base = w << 5;
      while (inv != 0) {
        zeroIndexes[j++] = base + Integer.numberOfTrailingZeros(inv);
        inv &= inv - 1;
      }
    }
    return zeroIndexes;
  }
}
