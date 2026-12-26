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
 * What the values of one column in one chunk of rows are, as far as their least and greatest can be told: a column
 * whose values are all texts, all exact numbers, all dates or all timestamps with no zone has an order of its own, any
 * other has none here.
 */
public enum ChunkValueKind {
    /** No value but NULL, or no row. */
    NONE,
    /** Every value that is not NULL is a text, ordered as texts compare. */
    TEXT,
    /** Every value that is not NULL is an exact number, ordered by value. */
    NUMBER,
    /** Every value that is not NULL is a date. */
    DATE,
    /** Every value that is not NULL is a timestamp with no zone. */
    TIMESTAMP,
    /** Values of another kind, or of several kinds: no least and no greatest unless all are one value. */
    OTHER;

    /** Whether the values of the kind have an order of their own here, so that a least and a greatest bound them. */
    public boolean isOrdered() {
        return this != NONE && this != OTHER;
    }
}
