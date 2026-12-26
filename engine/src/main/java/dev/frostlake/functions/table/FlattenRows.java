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

package dev.frostlake.functions.table;

import dev.frostlake.values.VariantValue;

/**
 * Where one FLATTEN call puts the rows it answers, column by column, in the order it answers them.
 */
public interface FlattenRows {

    /**
     * Takes one row.
     *
     * @param sequence  SEQ: the input record the call serves
     * @param key       KEY: a member's name, or null
     * @param path      PATH: where the element stands; null on the stand-in row of an input that is no container
     * @param index     INDEX: an element's position, or null
     * @param value     VALUE
     * @param container THIS: the container the row came from, or null
     */
    void add(Long sequence, String key, String path, Long index, Object value, VariantValue container);
}
