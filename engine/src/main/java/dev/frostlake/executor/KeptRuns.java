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

/**
 * Walks what stays of a list of rows when some go and others come, run by run: rows that stand together before and
 * after are one run, so the walk costs what changed and not what the list holds.
 */
final class KeptRuns {

    private final int held;
    private final int count;
    private final int[] removed;
    private final int[] added;
    private int r;
    private int a;
    private int old;
    private int now;
    private int from;
    private int to;
    private int length;

    /**
     * @param held    how many rows the list held
     * @param removed the places of the rows that go, in it and rising
     * @param added   the places of the rows that come, in the list it becomes and rising
     */
    KeptRuns(final int held, final int[] removed, final int[] added) {
        this.held = held;
        this.count = held - removed.length + added.length;
        this.removed = removed;
        this.added = added;
    }

    /**
     * Goes on to the next run of rows that stay.
     *
     * @return false where there is none left
     */
    boolean next() {
        while (true) {
            if (a < added.length && added[a] == now) {
                a++;
                now++;
            } else if (r < removed.length && removed[r] == old) {
                r++;
                old++;
            } else {
                break;
            }
        }
        final int oldEnd = r < removed.length ? removed[r] : held;
        final int nowEnd = a < added.length ? added[a] : count;
        final int run = Math.min(oldEnd - old, nowEnd - now);
        if (run <= 0) {
            if (old != held || now != count || r != removed.length || a != added.length) {
                throw new IllegalStateException("The rows that come do not stand at rising places of the table's rows");
            }
            return false;
        }
        from = old;
        to = now;
        length = run;
        old += run;
        now += run;
        return true;
    }

    /** Where the run began. */
    int from() {
        return from;
    }

    /** Where it begins now. */
    int to() {
        return to;
    }

    /** How many rows it holds. */
    int length() {
        return length;
    }
}
