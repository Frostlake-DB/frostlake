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

import dev.frostlake.metastore.model.Table;

/**
 * The target of an UPDATE that joins sources or of a MERGE, by the names the statement gives it: tells a column of the
 * target from one of a source where a value reads both.
 */
public final class DmlTargetScope {

    private final Table target;
    private final String alias;

    /**
     * @param target the target table
     * @param alias  the alias the statement gives it, or null
     */
    public DmlTargetScope(final Table target, final String alias) {
        this.target = target;
        this.alias = alias;
    }

    /**
     * Whether a name a subquery reads from the statement's joined row is a source's column: qualified by another name
     * than the target's, or bare and no column of the target.
     *
     * @param parts the name's parts, canonical
     * @return whether a source holds it
     */
    boolean readsSource(final String[] parts) {
        if (parts.length > 1) {
            final String qualifier = parts[parts.length - 2];
            return !qualifier.equalsIgnoreCase(alias) && !qualifier.equalsIgnoreCase(target.getName());
        }
        return !target.hasColumn(parts[0]);
    }
}
