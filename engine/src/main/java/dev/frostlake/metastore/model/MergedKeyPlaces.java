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

package dev.frostlake.metastore.model;

import dev.frostlake.storage.Row;

import java.util.ArrayList;
import java.util.List;

/**
 * A USING or NATURAL join's merged key by its places in the joined row: the key is the first of its copies that is not
 * NULL. It stands for a key whose name another relation of the FROM clause carries too, which {@code SELECT *} shows and
 * no name reads.
 *
 * <p>A star's slot for such a key is a number below -1, telling the key's place in its relation's list: -1 stays the
 * slot of a column read by its expression, and 0 and up that of a column of the row.
 */
public final class MergedKeyPlaces {

    private static final int FIRST_KEY_SLOT = -2;

    private final int shown;
    private final List<Integer> copies;

    /**
     * @param shown  the place of the copy whose column the star shows
     * @param copies the places of every copy, left first
     */
    public MergedKeyPlaces(final int shown, final List<Integer> copies) {
        this.shown = shown;
        this.copies = copies;
    }

    /** The place of the copy whose column the star shows. */
    public int getShown() {
        return shown;
    }

    /** The same key where its relation's columns stand {@code offset} places further on. */
    public MergedKeyPlaces shifted(final int offset) {
        final List<Integer> moved = new ArrayList<>(copies.size());
        for (final Integer copy : copies) {
            moved.add(Integer.valueOf(copy.intValue() + offset));
        }
        return new MergedKeyPlaces(shown + offset, moved);
    }

    /** The key's value in a joined row. */
    public Object read(final Row row) {
        for (final Integer copy : copies) {
            final Object value = copy.intValue() < row.size() ? row.getValue(copy.intValue()) : null;
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    /** The star slot of the key at {@code index} of its relation's list. */
    public static int slotOf(final int index) {
        return FIRST_KEY_SLOT - index;
    }

    /** Whether a star slot is a merged key's. */
    public static boolean isKeySlot(final int slot) {
        return slot <= FIRST_KEY_SLOT;
    }

    /** The index in its relation's list of the key a slot stands for. */
    public static int keyOf(final int slot) {
        return FIRST_KEY_SLOT - slot;
    }
}
