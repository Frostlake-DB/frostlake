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

package dev.frostlake.transaction;

import dev.frostlake.metastore.model.Stream;
import dev.frostlake.metastore.model.StreamRecord;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The change records a transaction's statements wrote into streams where DML applies at once, in the order they
 * were captured: undoing a statement, or the transaction, takes its records out of the streams again, so no stream
 * lists a change that was never committed.
 */
final class StreamCaptures {

    private final List<Stream> streams = new ArrayList<>();
    private final List<StreamRecord> records = new ArrayList<>();

    /** A stream captured a record. */
    synchronized void add(final Stream stream, final StreamRecord record) {
        streams.add(stream);
        records.add(record);
    }

    /** How many records were captured so far. */
    synchronized int size() {
        return records.size();
    }

    /**
     * Takes the records captured from an index on out of their streams, and forgets them.
     *
     * @return whether there was any
     */
    synchronized boolean dropFrom(final int first) {
        if (first >= records.size()) {
            return false;
        }
        final Map<Stream, Set<StreamRecord>> dropped = new IdentityHashMap<>();
        for (int i = first; i < records.size(); i++) {
            Set<StreamRecord> ofStream = dropped.get(streams.get(i));
            if (ofStream == null) {
                ofStream = Collections.newSetFromMap(new IdentityHashMap<StreamRecord, Boolean>());
                dropped.put(streams.get(i), ofStream);
            }
            ofStream.add(records.get(i));
        }
        for (final Map.Entry<Stream, Set<StreamRecord>> entry : dropped.entrySet()) {
            entry.getKey().dropCaptured(entry.getValue());
        }
        streams.subList(first, streams.size()).clear();
        records.subList(first, records.size()).clear();
        return true;
    }

    /** Forgets the records: they stand, their transaction committed. */
    synchronized void clear() {
        streams.clear();
        records.clear();
    }
}
