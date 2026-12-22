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

package dev.frostlake.examples;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;

/** Reads an answer as text, for the example tests to assert what each of their statements shows. */
final class ExampleRows {

    /** Static helpers only — never instantiated. */
    private ExampleRows() {
    }

    /** An answer's rows, cells joined by a bar and rows by {@code " ;; "}. */
    static String of(final ResultSet answer) {
        final StringBuilder out = new StringBuilder();
        for (final Row row : answer.getRows()) {
            out.append(out.length() == 0 ? "" : " ;; ");
            for (int i = 0; i < row.getValues().size(); i++) {
                out.append(i == 0 ? "" : "|").append(row.getValue(i));
            }
        }
        return out.toString();
    }

    /** A query's rows, as {@link #of(ResultSet)} reads them. */
    static String of(final DatabaseEngine engine, final String sql) {
        return of(engine.executeQuery(sql));
    }
}
