package android.util;

import java.util.HashMap;

/** The recorder only distinguishes presence from absence. */
public class LongSparseArray<T> {
    private final HashMap<Long, T> values = new HashMap<>();
    public void clear() { values.clear(); }
    public int indexOfKey(long key) { return values.containsKey(key) ? 0 : -1; }
    public void put(long key, T value) { values.put(key, value); }
    public T get(long key) { return values.get(key); }
}
