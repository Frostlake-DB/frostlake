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

package dev.frostlake.executor.copy;

import java.util.ArrayList;
import java.util.List;

/**
 * The rows of a streamed batch its load refuses, each judged alone, and the sentence each is refused with: what a load
 * that failed on one row's value found out about all of them.
 */
public final class RowsAtFault {

    private final List<Integer> positions = new ArrayList<Integer>();
    private final List<String> sentences = new ArrayList<String>();

    /**
     * Notes a row, after those before it in the batch.
     *
     * @param position where it stands in the batch, from 0
     * @param sentence what it is refused with
     */
    public void add(final int position, final String sentence) {
        positions.add(Integer.valueOf(position));
        sentences.add(sentence);
    }

    /** Where the rows stand in the batch, in its order. */
    public List<Integer> positions() {
        return new ArrayList<Integer>(positions);
    }

    /** The rows' refusals, in the same order. */
    public List<String> sentences() {
        return new ArrayList<String>(sentences);
    }
}
