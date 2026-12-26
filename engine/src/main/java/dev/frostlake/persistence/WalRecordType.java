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

package dev.frostlake.persistence;

/**
 * Kind of {@link WalRecord} in the write-ahead log: the statements of one committed transaction, a checkpoint
 * marker that records a durable state snapshot every preceding record folds into, or the marks of the counters a
 * statement drew from that no committed record may carry (see {@link CounterMark}), or a refresh of a secondary
 * database, whose applied content lies in a file beside the log, or what one refresh of a dynamic table published
 * (see {@link LoggedRefreshRecord}), or what a task's run or an alert's evaluation left beside what its statements
 * changed (see {@link LoggedRun}), or the place of a transaction whose record was taken back because it did not apply
 * after all: it holds nothing, and counts among the records the statements' places are counted in.
 */
public enum WalRecordType {
    TRANSACTION,
    CHECKPOINT,
    COUNTERS,
    REPLICA_REFRESH,
    DYNAMIC_TABLE_REFRESH,
    RUN,
    TAKEN_BACK
}
