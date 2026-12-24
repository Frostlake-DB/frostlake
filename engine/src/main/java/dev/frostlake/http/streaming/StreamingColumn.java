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

package dev.frostlake.http.streaming;

import java.util.Locale;

/**
 * A column of a default pipe's table, as a row's values are matched to it: its name, the type a value is converted
 * to, and whether the table gives it a value of its own - a DEFAULT, or an AUTOINCREMENT or IDENTITY generator -
 * when a row names none.
 */
public final class StreamingColumn {

    private final String name;
    private final String type;
    private final boolean defaulted;

    /**
     * @param name      the column's name, as the catalog spells it
     * @param type      the column's type, as DESCRIBE TABLE writes it
     * @param defaulted whether the table gives the column a value when a row names none
     */
    public StreamingColumn(final String name, final String type, final boolean defaulted) {
        this.name = name;
        this.type = type;
        this.defaulted = defaulted;
    }

    /** The column's name, as the catalog spells it. */
    public String name() {
        return name;
    }

    /**
     * Whether a column is this one in every respect a row's value depends on.
     *
     * @param other the other column
     * @return whether a row loads into either alike
     */
    public boolean sameAs(final StreamingColumn other) {
        return name.equals(other.name) && type.equals(other.type) && defaulted == other.defaulted;
    }

    /** Whether the table gives the column a value when a row names none. */
    public boolean isDefaulted() {
        return defaulted;
    }

    /**
     * The expression that reads the column's value from a row, the row being the first column of the source: the key
     * of the column's name, converted to the column's type. A VARIANT column takes the value as it is, a BINARY
     * column of a default pipe reads its text as BASE64, and a BOOLEAN column takes a number too (all documented).
     *
     * @return the expression
     */
    public String valueExpression() {
        final String read = "GET($1, " + StreamingNames.literal(name) + ")";
        final String kind = type.toUpperCase(Locale.ROOT);
        if (kind.startsWith("VARIANT")) {
            return read;
        }
        if (kind.startsWith("BINARY") || kind.startsWith("VARBINARY")) {
            return "TO_BINARY(" + read + "::VARCHAR, 'BASE64')";
        }
        if (kind.startsWith("BOOLEAN")) {
            // A number is a boolean as it is zero or not (documented); a VARIANT's cast takes a text or a boolean.
            return "IFF(TYPEOF(" + read + ") IN ('INTEGER', 'DECIMAL', 'DOUBLE'), " + read + "::DOUBLE <> 0, " + read
                + "::BOOLEAN)";
        }
        return read + "::" + type;
    }
}
