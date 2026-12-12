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
package dev.frostlake.transaction;

/**
 * Work for a transaction's end that touches only what belongs to one table the transaction changed, in one step a
 * reader finds done or not done: a table's load history, forgotten as a TRUNCATE of the table commits. A
 * transaction that leaves one such piece of work beside its rows is ended by a request that holds the rows of the
 * tables it changed and no more of the data (see {@link Transaction#endsHoldingRows}); with more than one, a reader
 * could find one done and the next not, so it is ended holding all of the data.
 */
public interface RowsHeldOutcome extends DataHeldOutcome {
}
