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

import dev.frostlake.storage.ReadMark;

/**
 * A read of a stream's change records up to those captured before a moment: the offset the read began at and the
 * record it ended at. A record captured later does not reach it unless it belongs before that moment, so a statement
 * that listed the changes up to where its transaction began is not stale because a later commit captured another.
 */
public final class StreamCut implements ReadMark {

    private final Stream stream;
    private final long sequence;
    private final long cut;
    private final long listedChanges;

    /**
     * @param stream        the stream read
     * @param sequence      the snapshot number the read ends before
     * @param cut           the records captured before it, as the read found them
     * @param listedChanges the stream's count of changes to what such a read lists, as the read found it
     */
    StreamCut(final Stream stream, final long sequence, final long cut, final long listedChanges) {
        this.stream = stream;
        this.sequence = sequence;
        this.cut = cut;
        this.listedChanges = listedChanges;
    }

    /**
     * Whether the mark is of a read that ends before a snapshot number at a record.
     *
     * @param atSequence the snapshot number
     * @param atCut      the record
     * @return true when it is
     */
    boolean endsAt(final long atSequence, final long atCut) {
        return sequence == atSequence && cut == atCut;
    }

    /**
     * Whether the mark is of a read that ends at a record.
     *
     * @param atCut the record
     * @return true when it is
     */
    boolean endsAt(final long atCut) {
        return cut == atCut;
    }

    @Override
    public boolean stands() {
        return stream.standsAsCut(sequence, cut, listedChanges);
    }
}
