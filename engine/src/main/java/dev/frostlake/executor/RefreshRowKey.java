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

import java.util.List;

/**
 * A dynamic table's row as a refresh looks it up among the rows the table held: the row's values with a hash drawn
 * once. Two keys are one row exactly when their values are equal, as two lists of them are.
 */
final class RefreshRowKey {

    private final List<Object> values;
    private final int hash;

    RefreshRowKey(final List<Object> values, final int hash) {
        this.values = values;
        this.hash = hash;
    }

    @Override
    public boolean equals(final Object other) {
        return other instanceof RefreshRowKey && ((RefreshRowKey) other).hash == hash
            && ((RefreshRowKey) other).values.equals(values);
    }

    @Override
    public int hashCode() {
        return hash;
    }
}
