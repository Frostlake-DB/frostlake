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

/**
 * One row of a batch as it is sent on to the table: the VARIANT the pipe reads, which is the row's JSON object as
 * PARSE_JSON reads its text, and for a default pipe the columns with a value of their own that the row names, since
 * a row that names such a column and one that leaves it to the table are loaded by different statements.
 */
public final class StreamingRow {

    private final Object value;
    private final int size;
    private final String shape;

    /**
     * @param value the row's JSON object, as a VARIANT
     * @param size  the length of the object's text
     * @param shape the defaulted columns the row names, as one text; empty where it names none
     */
    public StreamingRow(final Object value, final int size, final String shape) {
        this.value = value;
        this.size = size;
        this.shape = shape;
    }

    /** The row's JSON object, as the VARIANT a statement reads. */
    public Object value() {
        return value;
    }

    /** The length of the object's text: what the row counts towards the size of the statement that loads it. */
    public int size() {
        return size;
    }

    /** What tells the rows one statement loads from those another does. */
    public String shape() {
        return shape;
    }
}
