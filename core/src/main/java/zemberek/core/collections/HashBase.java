package zemberek.core.collections;

import com.google.common.base.Joiner;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;

/**
 * Linear probing Hash base class.
 */
abstract class HashBase<T> {

  static final int INITIAL_SIZE = 4;
  // Largest power of two that fits in an int. Key array length can not exceed this.
  static final int MAX_CAPACITY = 1 << 30;
  // Used for marking slots of deleted keys.
  static final Object TOMB_STONE = new Object();
  private static final double DEFAULT_LOAD_FACTOR = 0.55;
  // Key array.
  protected T[] keys;
  int keyCount;
  int removeCount;
  // When structure has this amount of keys, it expands the key and count arrays.
  int threshold;
  // This is the size-1 of the key and value array length. Array length is a value power of two
  protected int modulo;

  HashBase(int size) {
    if (size < 0) {
      throw new IllegalArgumentException("Size can not be negative. But it is " + size);
    }
    if (size > MAX_CAPACITY) {
      throw new IllegalArgumentException(
          "Size can not be larger than " + MAX_CAPACITY + ". But it is " + size);
    }
    // Tables smaller than INITIAL_SIZE are degenerate: their threshold rounds down to 0.
    int k = INITIAL_SIZE;
    while (k < size) {
      k <<= 1;
    }
    keys = (T[]) new Object[k];
    threshold = (int) (k * DEFAULT_LOAD_FACTOR);
    modulo = k - 1;
  }

  protected HashBase(HashBase<T> other, T[] keys) {
    this.keys = keys;
    this.threshold = other.threshold;
    this.modulo = other.modulo;
    this.keyCount = other.keyCount;
    this.removeCount = other.removeCount;
  }

  final boolean hasValidKey(int i) {
    if (i >= keys.length) {
      return false;
    }
    final T key = keys[i];
    return key != null && key != TOMB_STONE;
  }

  void expandCopyParameters(HashBase<T> h) {
    assert (h.keyCount == keyCount);
    this.keys = h.keys;
    this.modulo = h.modulo;
    this.threshold = h.threshold;
    this.removeCount = 0;
  }

  int newSize() {
    // Size from live keys rather than current array length so tombstone-heavy tables rehash in
    // place or shrink, while leaving 2x headroom under churn to avoid repeated rehashes.
    final long needed = keyCount + 1L;
    final long preferred = removeCount > 0 ? keyCount * 2L + 1 : needed;
    long smallestFit = -1;
    long capacity = INITIAL_SIZE;
    while (capacity <= MAX_CAPACITY) {
      long slack = (int) (capacity * DEFAULT_LOAD_FACTOR);
      if (smallestFit < 0 && needed < slack) {
        smallestFit = capacity;
      }
      if (preferred < slack) {
        return (int) capacity;
      }
      capacity <<= 1;
    }
    if (smallestFit > 0) {
      return (int) smallestFit;
    }
    throw new IllegalStateException("Too many items in collection " + this.getClass());
  }

  protected final void checkKey(T key) {
    if (key == null) {
      throw new IllegalArgumentException("Key cannot be null.");
    }
  }

  protected final int hash(T key) {
    final int h = key.hashCode() * 0x9E3779B9;
    return h ^ (h >>> 16);
  }

  /**
   * Inserts {@code key} into a freshly allocated table that contains no duplicates or tombstones.
   */
  final int insertFreshKey(T key) {
    int slot = hash(key) & modulo;
    while (keys[slot] != null) {
      slot = (slot + 1) & modulo;
    }
    keys[slot] = key;
    return slot;
  }

  /**
   * Claims a vacant or tombstoned slot for a newly inserted {@code key}, expanding first only when
   * {@code keyCount + removeCount >= threshold}.
   */
  final int claimSlot(T key, int locateResult) {
    if (keyCount + removeCount >= threshold) {
      expand();
      locateResult = locate(key);
    }
    int slot = -locateResult - 1;
    if (keys[slot] == TOMB_STONE) {
      removeCount--;
    }
    keys[slot] = key;
    keyCount++;
    return slot;
  }

  abstract void expand();

  /**
   * Fast read-only probe for {@code key}. Returns its slot index when present, or {@code -1} when
   * absent, without tracking tombstone insertion slots.
   */
  final int findSlot(T key) {
    final T[] tab = keys;
    final int mask = modulo;
    int slot = hash(key) & mask;
    while (true) {
      final T t = tab[slot];
      if (t == null) {
        return -1;
      }
      if (t == key || (t != TOMB_STONE && t.equals(key))) {
        return slot;
      }
      slot = (slot + 1) & mask;
    }
  }

  /**
   * Probes for {@code key}. Returns its non-negative slot index when present, or {@code -slot - 1}
   * pointing to the first tombstone (or terminating {@code null} slot) where {@code key} should be
   * inserted.
   */
  protected final int locate(T key) {
    final T[] tab = keys;
    final int mask = modulo;
    int slot = hash(key) & mask;
    int pointer = -1;
    while (true) {
      final T t = tab[slot];
      if (t == null) {
        return pointer < 0 ? (-slot - 1) : (-pointer - 1);
      }
      if (t == key) {
        return slot;
      }
      if (t == TOMB_STONE) {
        if (pointer < 0) {
          pointer = slot;
        }
      } else if (t.equals(key)) {
        return slot;
      }
      slot = (slot + 1) & mask;
    }
  }

  public boolean contains(T key) {
    checkKey(key);
    return findSlot(key) >= 0;
  }

  public T remove(T key) {
    checkKey(key);
    int k = locate(key);
    if (k < 0) {
      return null;
    }
    T removed = keys[k];
    keys[k] = (T) TOMB_STONE; // mark deletion
    keyCount--;
    removeCount++;
    return removed;
  }

  /**
   * @param key key object.
   * @return the original key equal to the key, if exists. null otherwise.
   */
  public T lookup(T key) {
    checkKey(key);
    int k = findSlot(key);
    return k >= 0 ? keys[k] : null;
  }


  /**
   * @return amount of keys
   */
  public int size() {
    return keyCount;
  }

  /**
   * @return amount of the hash slots.
   */
  int capacity() {
    return keys.length;
  }

  /**
   * an iterator for keys.
   *
   * @return key iterator
   */
  public Iterator<T> iterator() {
    return new KeyIterator();
  }

  /**
   * keys in a list
   *
   * @return list of keys
   */
  public List<T> getKeyList() {
    List<T> res = new ArrayList<>(keyCount);
    for (T key : keys) {
      if (key != null && key != TOMB_STONE) {
        res.add(key);
      }
    }
    return res;
  }

  /**
   * get keys in a set.
   *
   * @return keys
   */
  public Set<T> getKeySet() {
    Set<T> res = new HashSet<>(keyCount);
    for (T key : keys) {
      if (key != null && key != TOMB_STONE) {
        res.add(key);
      }
    }
    return res;
  }

  public String toString() {
    String keys;
    if (keyCount < 100) {
      keys = Joiner.on(", ").join(this.iterator());
    } else {
      StringBuilder sb = new StringBuilder();
      Iterator<T> it = iterator();
      int i = 0;
      while (it.hasNext() && i < 100) {
        sb.append(it.next().toString());
        if (i < 99) {
          sb.append(", ");
        }
        i++;
      }
      sb.append("...");
      keys = sb.toString();
    }
    return "[ Size = " + size() + " Capacity = " + capacity() +
        " Remove Count = " + removeCount + " Modulo = " + modulo +
        " Keys = " + keys + " ]";
  }

  private class KeyIterator implements Iterator<T> {

    // Index of the next slot to inspect. hasNext() only skips empty and tombstoned slots;
    // next() is the only method that consumes an element.
    int i;

    @Override
    public boolean hasNext() {
      while (i < keys.length && !hasValidKey(i)) {
        i++;
      }
      return i < keys.length;
    }

    @Override
    public T next() {
      if (!hasNext()) {
        throw new NoSuchElementException();
      }
      return keys[i++];
    }

    @Override
    public void remove() {
      throw new UnsupportedOperationException();
    }
  }
}
