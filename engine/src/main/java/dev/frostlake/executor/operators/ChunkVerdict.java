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

/** What a chunk's statistics say of one conjunct of a filter over the chunk's rows (see {@link ChunkSkipping}). */
enum ChunkVerdict {
    /** The conjunct is FALSE for every row of the chunk. */
    FALSE_FOR_ALL,
    /** The conjunct may hold for a row, and evaluating it faults for none: the next conjunct may be judged. */
    HARMLESS,
    /** Nothing is known: the chunk's rows are read. */
    UNKNOWN
}
