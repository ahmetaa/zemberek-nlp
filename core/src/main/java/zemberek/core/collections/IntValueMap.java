package zemberek.core.collections;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;

/**
 * A memory efficient and fast set like data structure with Integer values. Values can be between
 * Integer.MIN_VALUE and Integer.MAX_VALUE. Methods do not check for overflow or underflow. Class is
 * not thread safe.
 */
public class IntValueMap<T> extends HashBase<T> implements Iterable<T> {

  // Carries count values.
  private int[] values;

  public IntValueMap() {
    this(INITIAL_SIZE);
  }

  public IntValueMap(int size) {
    super(size);
    values = new int[keys.length];
  }

  /**
   * If key does not exist, it adds it with count value 1. Otherwise, it increments the count value
   * by 1.
   *
   * @param key key
   * @return the new value after addOrIncrement
   */
  public int addOrIncrement(T key) {
    return incrementByAmount(key, 1);
  }

  /**
   * Adds all keys in Iterable. If key does not exist, it adds it with count value 1. Otherwise, it
   * increments the count value by 1.
   *
   * @param keys key
   */
  public void addOrIncrementAll(Iterable<T> keys) {
    for (T t : keys) {
      incrementByAmount(t, 1);
    }
  }

  /**
   * Returns the count of the key. If key does not exist, returns 0.
   *
   * @param key key
   * @return count of the key
   */
  public int get(T key) {
    checkKey(key);
    int slot = findSlot(key);
    return slot >= 0 ? values[slot] : 0;
  }

  /**
   * Decrements the objects count.
   *
   * @param key key
   * @return value after decrement.
   */
  public int decrement(T key) {
    return incrementByAmount(key, -1);
  }

  /**
   * addOrIncrement the value by "amount". If value does not exist, it a applies set() operation.
   *
   * @param key key
   * @param amount amount to addOrIncrement
   * @return incremented value
   */
  public int incrementByAmount(T key, int amount) {
    checkKey(key);
    int l = locate(key);
    if (l >= 0) {
      return values[l] += amount;
    }
    int slot = claimSlot(key, l);
    values[slot] = amount;
    return amount;
  }

  @Override
  void expand() {
    IntValueMap<T> h = new IntValueMap<>(newSize());
    for (int i = 0; i < keys.length; i++) {
      if (hasValidKey(i)) {
        h.values[h.insertFreshKey(keys[i])] = values[i];
      }
    }
    h.keyCount = keyCount;
    expandCopyParameters(h);
    this.values = h.values;
  }

  public void put(T key, int value) {
    checkKey(key);
    int loc = locate(key);
    if (loc >= 0) {
      values[loc] = value;
    } else {
      int slot = claimSlot(key, loc);
      values[slot] = value;
    }
  }

  /**
   * @return a clone of value array.
   */
  public int[] copyOfValues() {
    int[] result = new int[keyCount];
    int k = 0;
    for (int i = 0; i < keys.length; i++) {
      if (hasValidKey(i)) {
        result[k] = values[i];
        k++;
      }
    }
    return result;
  }

  public List<Entry<T>> getAsEntryList() {
    List<Entry<T>> res = new ArrayList<>(keyCount);
    for (int i = 0; i < keys.length; i++) {
      if (hasValidKey(i)) {
        res.add(new Entry<>(keys[i], values[i]));
      }
    }
    return res;
  }

  public Iterator<Entry<T>> entryIterator() {
    return new EntryIterator();
  }

  public Iterable<Entry<T>> iterableEntries() {
    return EntryIterator::new;
  }

  public static class Entry<T> implements Comparable<Entry<T>> {

    public final T key;
    public final int count;

    public Entry(T key, int count) {
      this.key = key;
      this.count = count;
    }

    @Override
    public int compareTo(Entry<T> o) {
      return Integer.compare(o.count, count);
    }

    public String toString() {
      return key.toString() + ":" + count;
    }
  }

  private class EntryIterator implements Iterator<Entry<T>> {

    int i;
    int k;

    @Override
    public boolean hasNext() {
      return k < keyCount;
    }

    @Override
    public Entry<T> next() {
      while (i < keys.length && !hasValidKey(i)) {
        i++;
      }
      if (i == keys.length) {
        throw new NoSuchElementException();
      }
      Entry<T> te = new Entry<>(keys[i], values[i]);
      i++;
      k++;
      return te;
    }

    @Override
    public void remove() {
      throw new UnsupportedOperationException();
    }
  }
}