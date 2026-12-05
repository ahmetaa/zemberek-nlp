package zemberek.core.collections;

import zemberek.core.IntPair;

/**
 * A simple hashmap with integer keys and integer values. Implements open address linear probing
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
public final class IntIntMap extends CompactIntMapBase {

  public IntIntMap() {
    this(DEFAULT_INITIAL_CAPACITY);
  }

  public IntIntMap(int capacity) {
    super(capacity);
  }

  public void put(int key, int value) {
    putRaw(key, value);
  }

  public void increment(int key, int value) {
    checkKey(key);
    final long[] tab = entries;
    final int m = tab.length - 1;
    int slot = rehash(key) & m;
    while (true) {
      final long entry = tab[slot];
      final int t = (int) entry;
      if (t == key) {
        tab[slot] = packEntry(key, (int) (entry >>> 32) + value);
        return;
      }
      if (t == EMPTY) {
        if (keyCount >= threshold) {
          expandAndInsert(key, value);
        } else {
          tab[slot] = packEntry(key, value);
          keyCount++;
        }
        return;
      }
      slot = (slot + 1) & m;
    }
  }

  /**
   * Note that {@code NO_RESULT} is itself a legal value, so a key mapped to it can not be told
   * apart from a missing key by the return value alone. Use {@link #containsKey(int)} when the
   * map may hold {@code NO_RESULT} as a value.
   *
   * @return The value that is mapped to given {@code key}, or {@code NO_RESULT} if key does not
   * exist.
   * @throws IllegalArgumentException if key is {@code EMPTY}.
   */
  public int get(int key) {
    checkKey(key);
    final long[] tab = entries;
    final int m = tab.length - 1;
    int slot = rehash(key) & m;
    while (true) {
      final long entry = tab[slot];
      final int t = (int) entry;
      if (t == key) {
        return (int) (entry >>> 32);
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
  public int[] getValues() {
    int[] valueArray = new int[keyCount];
    int j = 0;
    for (long entry : entries) {
      if ((int) entry != EMPTY) {
        valueArray[j++] = (int) (entry >>> 32);
      }
    }
    return valueArray;
  }

  public IntPair[] getAsPairs() {
    IntPair[] pairs = new IntPair[keyCount];
    int c = 0;
    for (long entry : entries) {
      final int k = (int) entry;
      if (k != EMPTY) {
        pairs[c++] = new IntPair(k, (int) (entry >>> 32));
      }
    }
    return pairs;
  }
}