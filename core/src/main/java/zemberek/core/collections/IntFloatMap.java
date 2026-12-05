package zemberek.core.collections;

/**
 * A simple hashmap with integer keys and float values. Implements open address linear probing
 * algorithm. Constraints: <pre>
 * - Supports int key values in range (Integer.MIN_VALUE..Integer.MAX_VALUE];
 * - Does not implement Map interface
 * - Capacity can be max 1 << 30
 * - Load factor is between 0.9 and 0.5, it gets smaller as the map grows.
 * - Max size is 2^29 (~537M elements)
 * - Does not implement Iterable.
 * - Class is not thread safe.
 * </pre>
 */
public final class IntFloatMap extends CompactIntMapBase {

  public IntFloatMap() {
    this(DEFAULT_INITIAL_CAPACITY);
  }

  /**
   * @param capacity initial internal array size for capacity amount of key - values. It can not
   * be negative, but it can be zero. If value is not a power of two, size will be the nearest
   * larger power of two.
   */
  public IntFloatMap(int capacity) {
    super(capacity);
  }

  public void put(int key, float value) {
    putRaw(key, Float.floatToIntBits(value));
  }

  public void increment(int key, float value) {
    checkKey(key);
    final long[] tab = entries;
    final int m = tab.length - 1;
    int slot = rehash(key) & m;
    while (true) {
      final long entry = tab[slot];
      final int t = (int) entry;
      if (t == key) {
        final float updated = Float.intBitsToFloat((int) (entry >>> 32)) + value;
        tab[slot] = packEntry(key, Float.floatToIntBits(updated));
        return;
      }
      if (t == EMPTY) {
        final int raw = Float.floatToIntBits(value);
        if (keyCount >= threshold) {
          expandAndInsert(key, raw);
        } else {
          tab[slot] = packEntry(key, raw);
          keyCount++;
        }
        return;
      }
      slot = (slot + 1) & m;
    }
  }

  /**
   * Note that the returned {@code NO_RESULT} sentinel is a legal float value, so a key mapped to
   * it can not be told apart from a missing key by the return value alone. Use
   * {@link #containsKey(int)} when the map may hold that value.
   *
   * @return The value that is mapped to given {@code key}, or {@code NO_RESULT} if key does not
   * exist.
   * @throws IllegalArgumentException if key is {@code EMPTY}.
   */
  public float get(int key) {
    checkKey(key);
    final long[] tab = entries;
    final int m = tab.length - 1;
    int slot = rehash(key) & m;
    while (true) {
      final long entry = tab[slot];
      final int t = (int) entry;
      if (t == key) {
        return Float.intBitsToFloat((int) (entry >>> 32));
      }
      if (t == EMPTY) {
        return NO_RESULT;
      }
      slot = (slot + 1) & m;
    }
  }

  /**
   * @return The array of values in the map. Not ordered.
   */
  public float[] getValues() {
    float[] valueArray = new float[keyCount];
    int j = 0;
    for (long entry : entries) {
      if ((int) entry != EMPTY) {
        valueArray[j++] = Float.intBitsToFloat((int) (entry >>> 32));
      }
    }
    return valueArray;
  }
}