package dev.herdr.android.testing;

import android.content.SharedPreferences;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * {@link SharedPreferences} held in memory, for code that reads and saves its choices there.
 * android.jar's stubs throw on the JVM, so tests use this instead. An edit is invisible until
 * {@code apply} or {@code commit}, as on a device; {@link #reopened} is the same file read again
 * by a new process (same values, no listeners). Change listeners are not supported.
 */
public final class InMemoryPrefs implements SharedPreferences {
    private final Map<String, Object> disk;

    public InMemoryPrefs() {
        this(new HashMap<>());
    }

    private InMemoryPrefs(Map<String, Object> disk) {
        this.disk = disk;
    }

    /** Another instance over the same stored values, as after a restart. */
    public InMemoryPrefs reopened() {
        return new InMemoryPrefs(disk);
    }

    @Override public Map<String, ?> getAll() {
        return new HashMap<>(disk);
    }

    @Override public String getString(String key, String defValue) {
        return (String) disk.getOrDefault(key, defValue);
    }

    @SuppressWarnings("unchecked")
    @Override public Set<String> getStringSet(String key, Set<String> defValues) {
        Set<String> value = (Set<String>) disk.get(key);
        return value == null ? defValues : new HashSet<>(value);
    }

    @Override public int getInt(String key, int defValue) {
        return (Integer) disk.getOrDefault(key, defValue);
    }

    @Override public long getLong(String key, long defValue) {
        return (Long) disk.getOrDefault(key, defValue);
    }

    @Override public float getFloat(String key, float defValue) {
        return (Float) disk.getOrDefault(key, defValue);
    }

    @Override public boolean getBoolean(String key, boolean defValue) {
        return (Boolean) disk.getOrDefault(key, defValue);
    }

    @Override public boolean contains(String key) {
        return disk.containsKey(key);
    }

    @Override public Editor edit() {
        return new InMemoryEditor();
    }

    @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
        throw new UnsupportedOperationException("InMemoryPrefs has no change listeners");
    }

    @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
        throw new UnsupportedOperationException("InMemoryPrefs has no change listeners");
    }

    private final class InMemoryEditor implements Editor {
        private final Map<String, Object> puts = new HashMap<>();
        private final Set<String> removes = new HashSet<>();
        private boolean clear;

        private Editor put(String key, Object value) {
            if (value == null) return remove(key);
            removes.remove(key);
            puts.put(key, value);
            return this;
        }

        @Override public Editor putString(String key, String value) {
            return put(key, value);
        }

        @Override public Editor putStringSet(String key, Set<String> values) {
            return put(key, values == null ? null : new HashSet<>(values));
        }

        @Override public Editor putInt(String key, int value) {
            return put(key, value);
        }

        @Override public Editor putLong(String key, long value) {
            return put(key, value);
        }

        @Override public Editor putFloat(String key, float value) {
            return put(key, value);
        }

        @Override public Editor putBoolean(String key, boolean value) {
            return put(key, value);
        }

        @Override public Editor remove(String key) {
            puts.remove(key);
            removes.add(key);
            return this;
        }

        @Override public Editor clear() {
            clear = true;
            return this;
        }

        @Override public boolean commit() {
            if (clear) disk.clear();
            for (String key : removes) disk.remove(key);
            disk.putAll(puts);
            return true;
        }

        @Override public void apply() {
            commit();
        }
    }
}
