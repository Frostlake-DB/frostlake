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

import java.util.Collections;
import java.util.Map;
import java.util.Set;

/**
 * What a secondary database holds of its primary since its last refresh, taken before the next one asks for a copy:
 * the run of the primary's engine and the state its content was copied from, and each table's rows by the write mark
 * they had there. Within one run a mark names one content of one table for good, so a primary whose table still has
 * the mark need not send its rows again.
 */
public final class HeldReplica {

    private final String run;
    private final String state;
    private final Map<Long, CopiedTable> tables;

    /**
     * @param run    the run of the primary's engine the content was copied from
     * @param state  the primary's state it was copied from (see {@link DatabaseCopy#state}), or null where a refresh
     *               has to be applied even if the primary stands as it stood
     * @param tables the tables' rows, by their write marks on the primary
     */
    public HeldReplica(final String run, final String state, final Map<Long, CopiedTable> tables) {
        this.run = run;
        this.state = state;
        this.tables = Collections.unmodifiableMap(tables);
    }

    /** The run of the primary's engine the content was copied from. */
    public String run() {
        return run;
    }

    /** The primary's state the content was copied from, or null. */
    public String state() {
        return state;
    }

    /** The write marks of the tables whose rows are held. */
    public Set<Long> marks() {
        return tables.keySet();
    }

    /**
     * The rows held under a write mark.
     *
     * @param mark the mark
     * @return the rows, or null
     */
    CopiedTable table(final long mark) {
        return tables.get(Long.valueOf(mark));
    }
}
