/*
 * Copyright 2026 MLorek
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.frostlake.executor;

import com.sun.management.GarbageCollectorMXBean;
import com.sun.management.GcInfo;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.lang.management.RuntimeMXBean;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The heap of this JVM, by its management beans, asked for the last collection of each collector rather than told of
 * every one: a heap about to run out is collected dozens of times a second, and a thread that is handed them all falls
 * seconds behind.
 *
 * <p>The full collections of G1, Parallel and Serial go through the whole heap. ZGC and Shenandoah collect while the
 * statements run on, so what they leave may hold garbage, and a guard under them stops nothing.
 */
final class JvmHeapSource implements HeapSource {

    /** The collectors that go through the whole heap: Serial's, Parallel's and G1's. */
    private static final Set<String> WHOLE = Set.of("MarkSweepCompact", "PS MarkSweep", "G1 Old Generation");
    /** The ones that go through a part of it. */
    private static final Set<String> PARTIAL = Set.of("Copy", "PS Scavenge", "G1 Young Generation");

    /**
     * Parallel's pools that statements' data lies in. It keeps its two survivor spaces beside them, and lets those grow
     * to a third of the heap between them, so that its heap is full well before it holds the most the JVM names.
     */
    private static final Set<String> PARALLEL = Set.of("PS Eden Space", "PS Old Gen");

    private final Set<String> heapPools = new HashSet<String>();
    /** The collectors, those of the whole heap after those of a part of it, and how often each had collected. */
    private final List<GarbageCollectorMXBean> collectors = new ArrayList<GarbageCollectorMXBean>();
    private long[] counts;
    private com.sun.management.ThreadMXBean threads;
    private RuntimeMXBean runtime;

    @Override
    public boolean tells() {
        final ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        if (!(bean instanceof com.sun.management.ThreadMXBean)) {
            return false;
        }
        threads = (com.sun.management.ThreadMXBean) bean;
        if (!threads.isThreadAllocatedMemorySupported() || !threads.isThreadAllocatedMemoryEnabled()) {
            return false;
        }
        runtime = ManagementFactory.getRuntimeMXBean();
        for (final MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP) {
                heapPools.add(pool.getName());
            }
        }
        addCollectors(PARTIAL);
        final int partial = collectors.size();
        addCollectors(WHOLE);
        counts = new long[collectors.size()];
        for (int i = 0; i < counts.length; i++) {
            counts[i] = collectors.get(i).getCollectionCount();
        }
        return collectors.size() > partial;
    }

    private void addCollectors(final Set<String> names) {
        for (final java.lang.management.GarbageCollectorMXBean bean
                : ManagementFactory.getGarbageCollectorMXBeans()) {
            if (names.contains(bean.getName()) && bean instanceof GarbageCollectorMXBean) {
                collectors.add((GarbageCollectorMXBean) bean);
            }
        }
    }

    @Override
    public void look(final HeapGuard guard) {
        HeapReading later = null;
        for (int i = 0; i < counts.length; i++) {
            final GarbageCollectorMXBean collector = collectors.get(i);
            final long count = collector.getCollectionCount();
            if (count == counts[i]) {
                continue;
            }
            counts[i] = count;
            final HeapReading reading = lastOf(collector);
            if (reading == null) {
                continue;
            }
            if (later != null && later.beganMillis() <= reading.beganMillis()) {
                guard.collected(later);
                later = reading;
            } else if (later != null) {
                guard.collected(reading);
            } else {
                later = reading;
            }
        }
        if (later != null) {
            guard.collected(later);
        }
    }

    private HeapReading lastOf(final GarbageCollectorMXBean collector) {
        final GcInfo info = collector.getLastGcInfo();
        if (info == null) {
            return null;
        }
        long used = 0;
        long room = 0;
        for (final Map.Entry<String, MemoryUsage> pool : info.getMemoryUsageAfterGc().entrySet()) {
            if (heapPools.contains(pool.getKey())) {
                used += pool.getValue().getUsed();
            }
            if (PARALLEL.contains(pool.getKey())) {
                room += pool.getValue().getMax();
            }
        }
        final long max = Runtime.getRuntime().maxMemory();
        return new HeapReading(used, room > 0 ? Math.min(room, max) : max, WHOLE.contains(collector.getName()),
            info.getStartTime());
    }

    @Override
    public long allocatedBytes(final long threadId) {
        return threads.getThreadAllocatedBytes(threadId);
    }

    @Override
    public long usedBytes() {
        final Runtime heap = Runtime.getRuntime();
        return heap.totalMemory() - heap.freeMemory();
    }

    @Override
    public long nowMillis() {
        return runtime.getUptime();
    }
}
