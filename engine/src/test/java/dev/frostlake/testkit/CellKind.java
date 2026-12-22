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

package dev.frostlake.testkit;

import java.util.Locale;

/**
 * How a result column's cells are held to an expectation, read from the type the transport reports. Most cells
 * compare as text; two types have no one spelling across the transports.
 */
public enum CellKind {
    /** The cell's text is the answer: a NUMBER with its scale, a text with its spaces and its case. */
    TEXT,
    /** A double, which one transport spells {@code 5.0} and another {@code 5}: compared as a number. */
    FLOAT,
    /** A truth value, which one transport spells {@code true} and another {@code TRUE}. */
    BOOLEAN;

    /**
     * The kind of a column's cells.
     *
     * @param typeName the column's type as the transport names it, in any case, or null when it names none
     * @return the kind
     */
    public static CellKind of(final String typeName) {
        switch (typeName == null ? "" : typeName.toUpperCase(Locale.ROOT)) {
            case "FLOAT":
            case "FLOAT4":
            case "FLOAT8":
            case "DOUBLE":
            case "DOUBLE PRECISION":
            case "REAL":
                return FLOAT;
            case "BOOLEAN":
                return BOOLEAN;
            default:
                return TEXT;
        }
    }
}
