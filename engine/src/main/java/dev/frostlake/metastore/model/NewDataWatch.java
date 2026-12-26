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

package dev.frostlake.metastore.model;

/**
 * What a started alert on new data watches: the rows that arrived in the table or the view its condition reads since
 * it was last evaluated. The rows are captured by an append-only stream no schema lists, and the condition is kept
 * with its one source read through that stream, so that it sees the new rows alone while any other table it names
 * is read whole.
 */
public final class NewDataWatch {

    private final Stream arrivals;
    private final String source;
    private final View view;
    private final String condition;

    /**
     * @param arrivals  the stream capturing the rows that arrive
     * @param source    the table or the view watched, DB.SCHEMA.NAME
     * @param view      the view watched, or null for a table
     * @param condition the condition, its source read through the stream
     */
    public NewDataWatch(final Stream arrivals, final String source, final View view, final String condition) {
        this.arrivals = arrivals;
        this.source = source;
        this.view = view;
        this.condition = condition;
    }

    /** The stream capturing the rows that arrive. */
    public Stream getArrivals() {
        return arrivals;
    }

    /** The table or the view watched, DB.SCHEMA.NAME. */
    public String getSource() {
        return source;
    }

    /** The view watched, or null for a table. */
    public View getView() {
        return view;
    }

    /** The condition, its source read through the stream. */
    public String getCondition() {
        return condition;
    }
}
