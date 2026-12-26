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

/**
 * A whole number as a statement writes it, read for a property or a parameter that keeps it in an INT or a BIGINT. One
 * that does not fit is refused as the value the property cannot take that it is, in the sentence of its kind.
 */
public final class WrittenInteger {

    private WrittenInteger() {
    }

    /**
     * An INT a parameter is given.
     *
     * @param written   the number as written
     * @param parameter the parameter's name
     * @return the number
     */
    public static int ofParameter(final String written, final String parameter) {
        try {
            return Integer.parseInt(written);
        } catch (final NumberFormatException tooLarge) {
            throw new RuntimeException(SqlCompilationError.invalidValueForParameter(written, parameter));
        }
    }

    /**
     * An INT a property is given.
     *
     * @param written  the number as written
     * @param property the property's name
     * @return the number
     */
    public static int ofProperty(final String written, final String property) {
        try {
            return Integer.parseInt(written);
        } catch (final NumberFormatException tooLarge) {
            throw new RuntimeException(SqlCompilationError.invalidValueForProperty(written, property));
        }
    }

    /**
     * A BIGINT a parameter is given.
     *
     * @param written   the number as written
     * @param parameter the parameter's name
     * @return the number
     */
    public static long longOfParameter(final String written, final String parameter) {
        try {
            return Long.parseLong(written);
        } catch (final NumberFormatException tooLarge) {
            throw new RuntimeException(SqlCompilationError.invalidValueForParameter(written, parameter));
        }
    }

    /**
     * A BIGINT a property is given.
     *
     * @param written  the number as written, its sign with it
     * @param property the property's name
     * @return the number
     */
    public static long longOfProperty(final String written, final String property) {
        try {
            return Long.parseLong(written);
        } catch (final NumberFormatException tooLarge) {
            throw new RuntimeException(SqlCompilationError.invalidValueForProperty(written, property));
        }
    }
}
