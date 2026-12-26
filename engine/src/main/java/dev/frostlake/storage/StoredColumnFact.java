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

package dev.frostlake.storage;

/**
 * What a table's rows say of one column, and the table's count of writes it was drawn at: it stands until the next.
 *
 * @param <T> the fact
 */
final class StoredColumnFact<T> {

    private final long writeCount;
    private final T fact;

    StoredColumnFact(final long writeCount, final T fact) {
        this.writeCount = writeCount;
        this.fact = fact;
    }

    long writeCount() {
        return writeCount;
    }

    T fact() {
        return fact;
    }
}
