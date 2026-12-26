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

package dev.frostlake.executor.commands;

import dev.frostlake.metastore.model.Table;

import java.util.List;

/** A foreign key a table holds on a table that is dropped or replaced (see {@link ForeignKeyDependents#find}). */
final class HeldForeignKey {

    private final Table holder;
    private final List<String> columns;
    private final boolean outside;

    HeldForeignKey(final Table holder, final List<String> columns, final boolean outside) {
        this.holder = holder;
        this.columns = columns;
        this.outside = outside;
    }

    /** Whether the table that holds it is of another database than the table it references. */
    boolean isOutside() {
        return outside;
    }

    /** Drops the key, leaving its columns in place. */
    void drop() {
        holder.dropForeignKeyColumns(columns);
    }
}
