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

import dev.frostlake.metastore.CounterDraw;
import dev.frostlake.persistence.CounterMark;
import dev.frostlake.persistence.RefreshRowsFiles;

import java.util.List;

/** What an engine that keeps a write-ahead log gives {@link RecordedReads} to record a statement's reads with. */
public interface ReadsLog {

    /**
     * Whether the statement the calling thread runs goes to the log.
     *
     * @return whether it does, by its kind
     */
    boolean logsStatement();

    /**
     * Where what a record does not hold itself lies.
     *
     * @return the files beside the log
     */
    RefreshRowsFiles files();

    /**
     * Where the counters some draws came from stand now.
     *
     * @param draws the draws
     * @return a mark for each counter
     */
    List<CounterMark> marksOf(List<CounterDraw> draws);

    /**
     * Moves counters on at least as far as they are marked.
     *
     * @param marks the marks
     */
    void advance(List<CounterMark> marks);
}
