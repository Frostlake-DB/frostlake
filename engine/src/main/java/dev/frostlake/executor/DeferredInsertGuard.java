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

import dev.frostlake.metastore.EnforcedKey;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.TableStorage;
import dev.frostlake.transaction.TransactionWriteSet;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Statement-scoped duplicate-key guard for deferred-apply INSERTs. A new row is judged against the table as the
 * transaction sees it: the committed rows but for those it deleted, the new images of those it updated, and the rows
 * it inserted, so a key it freed is free and a key it took is taken. What the transaction holds is read once, as the
 * guard is made, and every accepted row's values are added, so validating n rows costs O(n) set probes.
 *
 * <p>The keys are the ones {@link EnforcedKey} names: every key of a hybrid table, and an ordinary table's only under
 * the opt-in {@code constraints.enforce.primaryKey} and {@code constraints.enforce.uniqueKey} flags (off by default —
 * they are otherwise informational, matching Snowflake). A committed row holding a primary key is found through the
 * storage; for a UNIQUE key the rows are walked once - unique indexes are intentionally not implemented. A key
 * another session commits after this look is found by the COMMIT (see {@link TableStorage#requireApplicable}).
 */
public final class DeferredInsertGuard {

    private final TableStorage base;
    private final TransactionWriteSet writeSet;
    private final String storageName;
    private final List<EnforcedKey> keys;
    /** The values each key holds; for the primary key, those of the rows the transaction wrote. */
    private final List<Set<List<Object>>> seen = new ArrayList<>();

    public DeferredInsertGuard(final Table table, final TableStorage base,
                               final TransactionWriteSet writeSet, final String fullyQualifiedName,
                               final boolean enforcePrimaryKey, final boolean enforceUniqueKey) {
        this.base = base;
        this.writeSet = writeSet;
        this.storageName = fullyQualifiedName;
        this.keys = EnforcedKey.of(table, enforcePrimaryKey, enforceUniqueKey);
        List<Row> held = null;
        for (final EnforcedKey key : keys) {
            if (!key.isPrimary() && held == null) {
                held = writeSet.overlayRows(fullyQualifiedName, base);
            }
            final Set<List<Object>> values = new HashSet<>();
            for (final Row row : key.isPrimary() ? writeSet.writtenRows(fullyQualifiedName) : held) {
                final List<Object> value = key.valueOf(row);
                if (value != null) {
                    values.add(value);
                }
            }
            seen.add(values);
        }
    }

    /**
     * Refuse {@code row} if it repeats a key a row of the table holds as the transaction sees it; an accepted row's
     * values are held from then on, so later rows of the same statement are checked against it too.
     */
    public void validate(final Row row) {
        for (int k = 0; k < keys.size(); k++) {
            final EnforcedKey key = keys.get(k);
            final List<Object> value = key.valueOf(row);
            if (value != null && (key.isPrimary() && isCommittedAndKept(value) || !seen.get(k).add(value))) {
                throw key.repeatedBy(row);
            }
        }
    }

    /** Whether a committed row the transaction left alone holds a primary key. */
    private boolean isCommittedAndKept(final List<Object> value) {
        final long holder = base.rowIdOfPrimaryKey(value);
        return holder >= 0 && !writeSet.isDeleted(storageName, holder)
            && writeSet.pendingUpdate(storageName, holder) == null;
    }
}
