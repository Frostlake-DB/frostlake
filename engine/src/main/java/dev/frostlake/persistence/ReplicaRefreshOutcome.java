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
 * What one refresh of a secondary database did: how much it carried, how much of it as the primary's own row
 * objects, and for how long it held the engine.
 */
public final class ReplicaRefreshOutcome {

    private final int tables;
    private final long rowsShared;
    private final long rowsCopied;
    private final long builtNanos;
    private final long heldNanos;
    private final boolean builtBeside;

    /**
     * @param tables      the tables the refreshed database holds
     * @param rowsShared  the rows it holds as the primary's own row objects
     * @param rowsCopied  the rows it holds as rows of its own
     * @param builtNanos  how long building the content took
     * @param heldNanos   for how long the engine was held alone to put it in place
     * @param builtBeside whether the content was built while the refreshing thread held nothing of the engine
     */
    public ReplicaRefreshOutcome(final int tables, final long rowsShared, final long rowsCopied,
                                 final long builtNanos, final long heldNanos, final boolean builtBeside) {
        this.tables = tables;
        this.rowsShared = rowsShared;
        this.rowsCopied = rowsCopied;
        this.builtNanos = builtNanos;
        this.heldNanos = heldNanos;
        this.builtBeside = builtBeside;
    }

    /** The tables the refreshed database holds. */
    public int tables() {
        return tables;
    }

    /** The rows it holds as row objects that were there: the primary's own, or its own from the refresh before. */
    public long rowsShared() {
        return rowsShared;
    }

    /** The rows it holds as rows of its own, read from a stream. */
    public long rowsCopied() {
        return rowsCopied;
    }

    /** How long building the content beside the standing database took, in nanoseconds. */
    public long builtNanos() {
        return builtNanos;
    }

    /** For how long the engine was held alone to put the content in place, in nanoseconds. */
    public long heldNanos() {
        return heldNanos;
    }

    /** Whether the content was built while the refreshing thread held nothing of the engine. */
    public boolean wasBuiltBeside() {
        return builtBeside;
    }
}
