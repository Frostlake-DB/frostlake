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

package dev.frostlake.persistence;

import dev.frostlake.storage.RowSource;
import dev.frostlake.storage.WrittenChunk;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a checkpoint's state holds of the rows of one table, or of one list of rows kept elsewhere: where the chunks of
 * each list lie. A chunk several points of the history share is held once, and a list names its chunks as runs of
 * following ones (see {@link PlaceRuns}).
 */
final class StoredRows implements Serializable {

    private static final long serialVersionUID = 1L;

    private long[][] chunks;
    private final List<int[]> lists = new ArrayList<int[]>();
    /** The chunks' numbers while the lists are added. */
    private transient Map<WrittenChunk, Integer> numbers = new IdentityHashMap<WrittenChunk, Integer>();
    private transient List<long[]> added = new ArrayList<long[]>();
    /** What the rows are read from, once a checkpoint is. */
    private transient RowSource source;

    /**
     * Adds a list.
     *
     * @param places where its chunks lie
     * @return the list's number
     */
    int add(final WrittenChunk[] places) {
        final int[] named = new int[places.length];
        for (int i = 0; i < places.length; i++) {
            Integer number = numbers.get(places[i]);
            if (number == null) {
                number = Integer.valueOf(added.size());
                numbers.put(places[i], number);
                added.add(places[i].runs());
            }
            named[i] = number.intValue();
        }
        lists.add(PlaceRuns.of(named, named.length));
        return lists.size() - 1;
    }

    /** Ends the adding of lists. */
    StoredRows whole() {
        chunks = added.toArray(new long[0][]);
        added = null;
        numbers = null;
        return this;
    }

    /** Every chunk's runs of places. */
    long[][] chunks() {
        return chunks;
    }

    void readFrom(final RowSource from) {
        source = from;
    }

    /** What the rows are read from; null before the checkpoint's frames are. */
    RowSource source() {
        return source;
    }

    /**
     * The chunks of a list, by number.
     *
     * @param list the list's number
     * @return the numbers
     */
    int[] named(final int list) {
        return PlaceRuns.places(lists.get(list));
    }
}
