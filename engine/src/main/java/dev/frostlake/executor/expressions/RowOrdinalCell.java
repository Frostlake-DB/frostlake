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

package dev.frostlake.executor.expressions;

/**
 * One thread's row ordinal (see {@link RowOrdinal}): the number, whether one is set, and the object the number
 * was last handed back or put back as, so that the same displaced ordinal is not made an object again for every
 * row of the evaluation that displaces it. An operator that reads many rows takes its thread's cell once (see
 * {@link RowOrdinal#cell}) and notes each row in it.
 */
public final class RowOrdinalCell {

    /** Made by {@link RowOrdinal} alone, one for a thread. */
    RowOrdinalCell() {
    }

    private long ordinal;
    private boolean set;
    /** The object of {@link #ordinal} while it is the one last handed back or put back, else null. */
    private Long boxed;

    /** Notes a row's ordinal and answers the one it displaced, or null where none was set. */
    public Long begin(final long next) {
        Long previous = null;
        if (set) {
            previous = boxed != null ? boxed : Long.valueOf(ordinal);
        }
        ordinal = next;
        set = true;
        boxed = null;
        return previous;
    }

    /** Puts back what {@link #begin} displaced; null clears. */
    public void end(final Long previous) {
        if (previous == null) {
            set = false;
            boxed = null;
        } else {
            ordinal = previous.longValue();
            set = true;
            boxed = previous;
        }
    }

    /** The ordinal, or 0 where none is set. */
    long current() {
        return set ? ordinal : 0L;
    }
}
