package zemberek.core.collections;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;

public class UIntValueMap<T> extends HashBase<T> implements Iterable<T> {

  // Carries unsigned integer values.
  private int[] values;

  public UIntValueMap() {
    this(INITIAL_SIZE);
  }

  public UIntValueMap(int size) {
    super(size);
    values = new int[keys.length];
  }

  /**
   * Returns the count of the key. If key does not exist, returns -1.
   *
   * @param key key
   * @return count of the key
   */
  public int get(T key) {
    checkKey(key);
    int slot = findSlot(key);
    return slot >= 0 ? values[slot] : -1;
  }

  @Override
  void expand() {
    UIntValueMap<T> h = new UIntValueMap<>(newSize());
    for (int i = 0; i < keys.length; i++) {
      if (hasValidKey(i)) {
        h.values[h.insertFreshKey(keys[i])] = values[i];
      }
    }
    h.keyCount = keyCount;
    expandCopyParameters(h);
    this.values = h.values;
  }

  /**
   * Sets the key with the value. If there is a matching key, it overwrites it (key and the value).
   *
   * @param key key
   * @param value value
   */
  public void put(T key, int value) {
    checkKey(key);
    if (value < 0) {
      throw new IllegalArgumentException("Value cannot be negative : " + value);
    }
    int loc = locate(key);
    if (loc >= 0) {
      keys[loc] = key;
      values[loc] = value;
    } else {
      int slot = claimSlot(key, loc);
      values[slot] = value;
    }
  }

  /**
   * If key does not exist, it adds it with count value 1. Otherwise, it increments the count value
   * by 1.
   *
   * @param key key
   * @return the new value after addOrIncrement
   */
  public int increment(T key) {
    return incrementByAmount(key, 1);
  }

  /**
   * Adds all keys in Iterable. If key does not exist, it adds it with count value 1. Otherwise, it
   * increments the count value by 1.
   *
   * @param keys key
   */
  public void incrementAll(Iterable<T> keys) {
    for (T t : keys) {
      incrementByAmount(t, 1);
    }
  }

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
      int newValue = values[l] + amount;
      if (newValue < 0) {
        throw new IllegalStateException("Value reached to negative.");
      }
      values[l] = newValue;
      return newValue;
    }
    // Values of this map are unsigned, so validate before writing anything.
    if (amount < 0) {
      throw new IllegalStateException("Value reached to negative.");
    }
    int slot = claimSlot(key, l);
    values[slot] = amount;
    return amount;
  }

  public List<IntValueMap.Entry<T>> getAsEntryList() {
    List<IntValueMap.Entry<T>> res = new ArrayList<>(keyCount);
    for (int i = 0; i < keys.length; i++) {
      if (hasValidKey(i)) {
        res.add(new IntValueMap.Entry<>(keys[i], values[i]));
      }
    }
    return res;
  }

  public Iterator<IntValueMap.Entry<T>> entryIterator() {
    return new EntryIterator();
  }

  public Iterable<IntValueMap.Entry<T>> iterableEntries() {
    return EntryIterator::new;
  }

  /**
   * counts the items whose values are larger than amount
   *
   * @param amount amount to check size
   * @return count.
   */
  public int sizeLarger(int amount) {
    int count = 0;
    for (int i = 0; i < keys.length; i++) {
      if (hasValidKey(i) && values[i] > amount) {
        count++;
      }
    }
    return count;
  }

  /**
   * counts the items those values are smaller than amount
   *
   * @param amount amount to check size
   * @return count.
   */
  public int sizeSmaller(int amount) {
    int count = 0;
    for (int i = 0; i < keys.length; i++) {
      if (hasValidKey(i) && values[i] < amount) {
        count++;
      }
    }
    return count;
  }

  /**
   * returns the max value.
   *
   * @return the max value in the map. If map is empty, returns 0.
   */
  public int maxValue() {
    int max = 0;
    for (int i = 0; i < keys.length; i++) {
      if (hasValidKey(i) && values[i] > max) {
        max = values[i];
      }
    }
    return max;
  }

  /**
   * returns the min value.
   *
   * @return the min value in the map. If map is empty, returns {@link Integer#MAX_VALUE}.
   */
  public int minValue() {
    int min = Integer.MAX_VALUE;
    for (int i = 0; i < keys.length; i++) {
      if (hasValidKey(i) && values[i] < min) {
        min = values[i];
      }
    }
    return min;
  }

  public long sumOfValues(int minValue, int maxValue) {
    long sum = 0;
    for (int i = 0; i < keys.length; i++) {
      int value = values[i];
      if (hasValidKey(i) && value >= minValue && value <= maxValue) {
        sum += value;
      }
    }
    return sum;
  }

  public int[] valueArray() {
    int[] result = new int[size()];
    int j = 0;
    for (int i = 0; i < keys.length; i++) {
      if (hasValidKey(i)) {
        result[j++] = values[i];
      }
    }
    return result;
  }

  public long sumOfValues() {
    long sum = 0;
    for (int i = 0; i < keys.length; i++) {
      if (hasValidKey(i)) {
        sum += values[i];
      }
    }
    return sum;
  }

  private class EntryIterator implements Iterator<IntValueMap.Entry<T>> {

    int i;
    int k;

    @Override
    public boolean hasNext() {
      return k < keyCount;
    }

    @Override
    public IntValueMap.Entry<T> next() {
      while (i < keys.length && !hasValidKey(i)) {
        i++;
      }
      if (i == keys.length) {
        throw new NoSuchElementException();
      }
      IntValueMap.Entry<T> te = new IntValueMap.Entry<>(keys[i], values[i]);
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