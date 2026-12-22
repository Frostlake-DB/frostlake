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

package dev.frostlake.metastore;

import dev.frostlake.metastore.model.ForeignKeyConstraint;
import dev.frostlake.metastore.model.Table;

/** A foreign key and the hybrid table that holds it (see {@link HybridForeignKeys#on}). */
public final class HybridForeignKey {

    private final Table child;
    private final String childName;
    private final ForeignKeyConstraint key;

    HybridForeignKey(final Table child, final String childName, final ForeignKeyConstraint key) {
        this.child = child;
        this.childName = childName;
        this.key = key;
    }

    /** @return the table that holds the key */
    public Table child() {
        return child;
    }

    /** @return that table's full name, which its rows are stored by */
    public String childName() {
        return childName;
    }

    /** @return the key */
    public ForeignKeyConstraint key() {
        return key;
    }
}
