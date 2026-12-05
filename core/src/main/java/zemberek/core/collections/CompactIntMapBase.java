package zemberek.core.collections;

import java.util.Arrays;

public abstract class CompactIntMapBase {

  public static final int NO_RESULT = Integer.MIN_VALUE;
  static final int DEFAULT_INITIAL_CAPACITY = 4;
  // Special key value to mark empty cells; upper half is pre-filled with NO_RESULT.
  static final int EMPTY = NO_RESULT;
  private static final long EMPTY_ENTRY = packEntry(EMPTY, NO_RESULT);

  static final int MAX_CAPACITY = 1 << 30;
  // Backing array for keys and values. Each 64-bit slot stores a packed (key, value) pair.
  long[] entries;
  // Number of live keys in the map.
  int keyCount;
  int threshold;

  /**
   * @param capacity initial internal array size for capacity amount of key - values. It can not
   * be negative, but it can be zero. If value is not a power of two, size will be the nearest
   * larger power of two.
   */
  CompactIntMapBase(int capacity) {
    capacity = nearestPowerOf2Capacity(capacity, MAX_CAPACITY);
    entries = new long[capacity];
    Arrays.fill(entries, EMPTY_ENTRY);
    threshold = (int) (capacity * calculateLoadFactor(capacity));
  }

  static int nearestPowerOf2Capacity(int capacity, int maxCapacity) {
    if (capacity < 0) {
      throw new IllegalArgumentException("Capacity can not be negative: " + capacity);
    }
    // Tables smaller than the default are degenerate: their threshold rounds down to 0.
    long k = DEFAULT_INITIAL_CAPACITY;
    while (k < capacity) {
      k <<= 1;
    }
    if (k > maxCapacity) {
      throw new IllegalArgumentException("Map too large: " + capacity);
    }
    return (int) k;
  }

  static float calculateLoadFactor(int capacity) {
    // Note: Never return 1.0 as load factor. Backing array should have
    // at least one empty slot.
    if (capacity <= 4) {
      return 0.9f;
    } else if (capacity <= 16) {
      return 0.75f;
    } else if (capacity <= 128) {
      return 0.70f;
    } else if (capacity <= 512) {
      return 0.65f;
    } else if (capacity <= 2048) {
      return 0.60f;
    } else {
      return 0.5f;
    }
  }

  static long packEntry(int key, int rawValue) {
    return (key & 0xFFFF_FFFFL) | ((long) rawValue << 32);
  }

  static int rehash(int key) {
    final int h = key * 0x9E3779B9;
    return h ^ (h >>> 16);
  }

  public int capacity() {
    return entries.length;
  }

  public int size() {
    return keyCount;
  }

  final void checkKey(int key) {
    if (key == EMPTY) {
      throw new IllegalArgumentException("Illegal key: " + key);
    }
  }

  public boolean hasKey(int i) {
    return (int) entries[i] != EMPTY;
  }

  public boolean containsKey(int key) {
    if (key == EMPTY) {
      return false;
    }
    final long[] tab = entries;
    final int m = tab.length - 1;
    int slot = rehash(key) & m;
    while (true) {
      final int t = (int) tab[slot];
      if (t == key) {
        return true;
      }
      if (t == EMPTY) {
        return false;
      }
      slot = (slot + 1) & m;
    }
  }

  final void putRaw(int key, int rawValue) {
    checkKey(key);
    final long[] tab = entries;
    final int m = tab.length - 1;
    int slot = rehash(key) & m;
    while (true) {
      final int t = (int) tab[slot];
      if (t == key) {
        tab[slot] = packEntry(key, rawValue);
        return;
      }
      if (t == EMPTY) {
        if (keyCount >= threshold) {
          expandAndInsert(key, rawValue);
        } else {
          tab[slot] = packEntry(key, rawValue);
          keyCount++;
        }
        return;
      }
      slot = (slot + 1) & m;
    }
  }

  final void expandAndInsert(int key, int rawValue) {
    expand();
    final long[] tab = entries;
    final int m = tab.length - 1;
    int slot = rehash(key) & m;
    while ((int) tab[slot] != EMPTY) {
      slot = (slot + 1) & m;
    }
    tab[slot] = packEntry(key, rawValue);
    keyCount++;
  }

  /**
   * Removes {@code key} and compacts its probe cluster via Knuth's Algorithm R backward-shift
   * deletion so probe chains remain contiguous without tombstones.
   */
  public void remove(int key) {
    checkKey(key);
    final long[] tab = entries;
    final int m = tab.length - 1;
    int slot = rehash(key) & m;
    while (true) {
      final int k = (int) tab[slot];
      if (k == EMPTY) {
        return;
      }
      if (k == key) {
        keyCount--;
        shiftKeys(slot);
        return;
      }
      slot = (slot + 1) & m;
    }
  }

  private void shiftKeys(int pos) {
    final long[] tab = entries;
    final int m = tab.length - 1;
    int last;
    while (true) {
      pos = ((last = pos) + 1) & m;
      while (true) {
        final long entry = tab[pos];
        final int k = (int) entry;
        if (k == EMPTY) {
          tab[last] = EMPTY_ENTRY;
          return;
        }
        final int slot = rehash(k) & m;
        if (last <= pos ? (last >= slot || slot > pos) : (last >= slot && slot > pos)) {
          tab[last] = entry;
          break;
        }
        pos = (pos + 1) & m;
      }
    }
  }

  private void expand() {
    if (entries.length == MAX_CAPACITY) {
      throw new IllegalStateException("Map size is too large.");
    }
    final int newCap = entries.length << 1;
    final int newMask = newCap - 1;
    final long[] newEntries = new long[newCap];
    Arrays.fill(newEntries, EMPTY_ENTRY);
    for (long entry : entries) {
      final int k = (int) entry;
      if (k != EMPTY) {
        int slot = rehash(k) & newMask;
        while ((int) newEntries[slot] != EMPTY) {
          slot = (slot + 1) & newMask;
        }
        newEntries[slot] = entry;
      }
    }
    this.entries = newEntries;
    this.threshold = (int) (newCap * calculateLoadFactor(newCap));
  }

  /**
   * @return The array of keys in the map. Not ordered.
   */
  public int[] getKeys() {
    int[] keyArray = new int[keyCount];
    int c = 0;
    for (long entry : entries) {
      final int k = (int) entry;
      if (k != EMPTY) {
        keyArray[c++] = k;
      }
    }
    return keyArray;
  }
}
