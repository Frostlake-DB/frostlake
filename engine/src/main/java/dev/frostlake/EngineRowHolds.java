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
package dev.frostlake;

import dev.frostlake.storage.RowReader;
import dev.frostlake.storage.RowsLocked;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * What one thread holds of the tables' rows while it shares the engine's data (see {@link EngineDataLock}): the
 * tables whose rows it reads, shared, and the ones a statement of it applies its changes to, alone.
 *
 * <p>One thread uses it, its own.
 */
final class EngineRowHolds {

    /** The tables whose rows the thread shares. */
    final Set<RowsLocked> shared = Collections.newSetFromMap(new IdentityHashMap<RowsLocked, Boolean>());

    /** The tables whose rows the thread holds alone. */
    final Set<RowsLocked> alone = Collections.newSetFromMap(new IdentityHashMap<RowsLocked, Boolean>());

    /** What the thread's reads were told to before this engine's data was shared. */
    RowReader displaced;

    /**
     * What the thread does on meeting a table whose rows another request holds, where it may not wait for them: it
     * holds a database alone (see {@link LocalRefusal}); null where it waits its turn.
     */
    LocalRefusal refusal;

    /** Lets go of every table's rows the thread shares. */
    void releaseShared() {
        if (shared.isEmpty()) {
            return;
        }
        for (final RowsLocked table : shared) {
            table.rowsLock().readLock().unlock();
        }
        shared.clear();
    }

    /** Lets go of every table's rows the thread holds alone. */
    void releaseAlone() {
        if (alone.isEmpty()) {
            return;
        }
        final List<RowsLocked> held = new ArrayList<RowsLocked>(alone);
        alone.clear();
        for (final RowsLocked table : held) {
            table.rowsLock().writeLock().unlock();
        }
    }
}
