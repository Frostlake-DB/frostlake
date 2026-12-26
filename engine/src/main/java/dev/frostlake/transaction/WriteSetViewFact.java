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
 * What a transaction's view of a table's rows said for a plan, with the two counts the view stood at when it was
 * read: the writes the table's committed rows had taken and the changes the transaction's own pending rows had. It
 * is the view's answer for as long as both counts stand (see {@link TransactionWriteSet#viewFact}).
 */
final class WriteSetViewFact {

    private final long committedWrites;
    private final long ownChanges;
    private final Object fact;

    WriteSetViewFact(final long committedWrites, final long ownChanges, final Object fact) {
        this.committedWrites = committedWrites;
        this.ownChanges = ownChanges;
        this.fact = fact;
    }

    /** Whether the view stands as it stood when the fact was read. */
    boolean standsAt(final long writes, final long changes) {
        return committedWrites == writes && ownChanges == changes;
    }

    Object fact() {
        return fact;
    }
}
