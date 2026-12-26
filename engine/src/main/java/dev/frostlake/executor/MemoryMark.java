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

import dev.frostlake.storage.Row;

import java.util.Set;

/**
 * What a statement's budget counted when it was asked (see {@link QueryMemory#mark}), by what holds it: the state to
 * come back to once what was built since is let go. A stage's output is told by one too, by its rows and their values.
 */
public final class MemoryMark {

    /** The rows of the pipeline's stages, without their values. */
    long rows;
    /** The values the stages made: a large one once, the short ones by a sample. */
    long values;
    /** What a stage gathers to compute its rows and lets go with its end: a group's values, a set of keys. */
    long state;
    /** The relations read by the pipelines running, each kept until the pipeline reading it ends. */
    long pinned;
    /** The part of {@link #pinned} that was there before the expression being computed. */
    long relations;
    /** The answers of subqueries kept for the rows to come. */
    long kept;
    /** The values an expression being computed has made and not handed on yet. */
    long passing;
    /** How many rows and values the stage charged. */
    long charges;
    /** The large values the stage counted, by identity. */
    Set<Object> counted;
    /** The short values the sampled rows of the stage held, by identity. */
    Set<Object> sampled;
    /** The row the stage charged last, whose values the next one may share. */
    Row last;

    MemoryMark() {
    }

    /** All of it but the kept answers. */
    long withoutKept() {
        return rows + values + state + pinned + passing;
    }
}
