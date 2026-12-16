package android.util;

import java.util.Arrays;

public class SparseArray<T> {
    private final int[] keys = new int[1024];
    private final Object[] values = new Object[keys.length];
    private int n;
    public int size() { return n; }
    @SuppressWarnings("unchecked")
    public T get(int key) {
        int i = Arrays.binarySearch(keys, 0, n, key);
        return i < 0 ? null : (T) values[i];
    }
    public void put(int key, T value) {
        int i = Arrays.binarySearch(keys, 0, n, key);
        if (i < 0) {
            i = ~i;
            System.arraycopy(keys, i, keys, i + 1, n - i);
            System.arraycopy(values, i, values, i + 1, n - i);
            keys[i] = key;
            n++;
        }
        values[i] = value;
    }
}
