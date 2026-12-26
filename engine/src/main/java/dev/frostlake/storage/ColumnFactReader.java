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

import java.util.List;

/**
 * Reads from a table's rows what a plan asks of them - a column's days, the one value it holds, whether it holds
 * anything but NULLs - for {@link TableStorage#columnFact} to keep until the rows are written.
 *
 * @param <T> the fact
 */
public interface ColumnFactReader<T> {

    /**
     * Reads the fact.
     *
     * @param rows every row the table holds
     * @return the fact, which may be null
     */
    T read(List<Row> rows);
}
