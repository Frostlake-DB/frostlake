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
package dev.frostlake.executor.operators;

import dev.frostlake.storage.Row;

import java.util.List;

/** How a grouping treats the groups an aggregation policy holds too small to be shown. */
public interface SmallGroupFold {

    /**
     * Whether a group is large enough to be shown.
     *
     * @param groupRows the group's rows
     * @return true when it is
     */
    boolean reachesFloor(List<Row> groupRows);

    /** Whether the folded groups answer a row together; not where only a group of a known key is asked for. */
    boolean showsRemainder();

    /**
     * The folded rows as the remainder's items and the clauses after the grouping read them: no key of a folded
     * group is among them. Where they are too few to be shown, every aggregate over them reads NULL.
     *
     * @param foldedRows the rows of every folded group; empty for an implicit group over no row
     * @param shown      whether they are enough, together, for their aggregates to be shown
     * @return the rows to read
     */
    List<Row> remainder(List<Row> foldedRows, boolean shown);
}
