package com.tongji.is3.poc.adapter;

import com.tongji.is3.poc.adapter.DataServiceAdapter.Asset;
import com.tongji.is3.poc.adapter.DataServiceAdapter.VerifiedAsset;
import java.util.LinkedHashMap;
import java.util.function.Supplier;

/** 只缓存完成摘要核验的只读副本，响应结束前持有独立引用。 */
final class VerifiedRangeCache implements AutoCloseable {
    private static final long MAX_BYTES = 128L * 1024 * 1024;
    private static final int MAX_ENTRIES = 32;
    private final LinkedHashMap<Key, Entry> entries = new LinkedHashMap<>(32, 0.75f, true);
    private final Object[] stripes = new Object[16];
    private long bytes, hits, misses, verifiedBytes;
    private boolean closed;

    VerifiedRangeCache() {
        java.util.Arrays.setAll(stripes, i -> new Object());
    }

    VerifiedAsset acquire(String project, Asset asset, Supplier<String> fingerprint, Supplier<VerifiedAsset> verify) {
        String generation = fingerprint.get();
        if (generation == null || asset.bytes() > MAX_BYTES) return verify.get();
        var key = new Key(project, asset, generation);
        synchronized (stripes[Math.floorMod(key.hashCode(), stripes.length)]) {
            synchronized (this) {
                Entry existing = entries.get(key);
                if (existing != null) { hits++; return lease(existing); }
                misses++;
            }
            VerifiedAsset owner = verify.get();
            try {
                if (!generation.equals(fingerprint.get())) return owner;
                synchronized (this) {
                    if (closed) return owner;
                    var entry = new Entry(owner);
                    entries.put(key, entry);
                    bytes += asset.bytes();
                    verifiedBytes += asset.bytes();
                    var held = lease(entry);
                    while (entries.size() > MAX_ENTRIES || bytes > MAX_BYTES) retire(entries.pollFirstEntry().getValue());
                    return held;
                }
            } catch (RuntimeException failure) {
                owner.close();
                throw failure;
            }
        }
    }

    private VerifiedAsset lease(Entry entry) {
        entry.references++;
        return new VerifiedAsset(entry.owner.asset(), entry.owner.path(), () -> release(entry));
    }

    private synchronized void release(Entry entry) {
        if (--entry.references == 0 && entry.retired) entry.owner.close();
    }

    private void retire(Entry entry) {
        bytes -= entry.owner.asset().bytes();
        entry.retired = true;
        if (entry.references == 0) entry.owner.close();
    }

    synchronized Stats stats() { return new Stats(hits, misses, verifiedBytes, bytes); }
    record Stats(long hits, long misses, long verifiedBytes, long retainedBytes) {}
    @Override public synchronized void close() {
        closed = true;
        entries.values().forEach(this::retire);
        entries.clear();
    }

    private record Key(String project, Asset asset, String generation) {}
    private static final class Entry {
        final VerifiedAsset owner;
        int references;
        boolean retired;
        Entry(VerifiedAsset owner) { this.owner = owner; }
    }
}
