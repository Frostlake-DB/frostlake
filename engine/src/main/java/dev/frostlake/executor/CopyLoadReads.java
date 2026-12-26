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
import dev.frostlake.metastore.LoadRecord;
import dev.frostlake.metastore.StatementDraws;
import dev.frostlake.persistence.CheckpointDebt;
import dev.frostlake.persistence.CounterMark;
import dev.frostlake.persistence.LoadRecordSnapshot;
import dev.frostlake.storage.Row;
import dev.frostlake.transaction.TableLockWait;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One COPY's load as the write-ahead log keeps it (see {@link RecordedReads}): the rows it stored, the files that count
 * as loaded, their records in the load history, the counters it drew from and the rows it answered. A replay stores the
 * same rows and reads no file. A load that is not recorded, or that failed, owes a checkpoint.
 */
public final class CopyLoadReads {

    private static final Logger logger = LoggerFactory.getLogger(CopyLoadReads.class);

    private final RecordedReads reads;
    private boolean begun;
    private boolean owedBefore;
    private int drawnBefore;
    private ReadRecorder recorder;

    CopyLoadReads(final RecordedReads reads) {
        this.reads = reads;
    }

    /**
     * The load begins: from here on it depends on the stage's files.
     *
     * @return the load a replayed COPY made when it first ran, or null where it is to read its files
     */
    public CopyLoad begin() {
        final RecordedRead recorded = reads.next(RecordedReads.COPY, false);
        if (recorded != null) {
            return replayed(recorded);
        }
        begun = true;
        owedBefore = CheckpointDebt.settle();
        CheckpointDebt.owe();
        drawnBefore = StatementDraws.drawnSoFar();
        return null;
    }

    private CopyLoad replayed(final RecordedRead recorded) {
        try {
            final List<?> head = recorded.head();
            final List<Row> rows = recorded.rows();
            StatementDraws.skipReplayed(((Integer) head.get(1)).intValue());
            final List<CounterMark> marks = new ArrayList<CounterMark>();
            for (final Object each : (List<?>) head.get(2)) {
                final List<?> mark = (List<?>) each;
                marks.add(new CounterMark((String) mark.get(0), (String) mark.get(1), (String) mark.get(2),
                    (String) mark.get(3), ((Long) mark.get(4)).longValue()));
            }
            reads.log().advance(marks);
            final List<String> files = new ArrayList<String>();
            for (final Object file : (List<?>) head.get(3)) {
                files.add((String) file);
            }
            final List<LoadRecord> history = new ArrayList<LoadRecord>();
            for (final Object record : (List<?>) head.get(4)) {
                history.add(((LoadRecordSnapshot) record).toRecord());
            }
            final List<Row> answered = new ArrayList<Row>();
            for (final Object row : (List<?>) head.get(5)) {
                answered.add(new Row(new ArrayList<Object>((List<?>) row)));
            }
            return new CopyLoad(((Boolean) head.get(0)).booleanValue(), rows, files, history, answered);
        } catch (final ClassCastException | IndexOutOfBoundsException otherwise) {
            throw RecordedRead.unreadable(otherwise);
        }
    }

    /**
     * Writes the load, before its rows are stored.
     *
     * @param load what it read
     */
    public void write(final CopyLoad load) {
        if (!begun) {
            return;
        }
        recorder = reads.begin();
        if (recorder == null) {
            return;
        }
        final List<CounterDraw> drawn = StatementDraws.since(drawnBefore);
        final ArrayList<Object> marks = new ArrayList<Object>();
        for (final CounterMark mark : drawn.isEmpty() ? Collections.<CounterMark>emptyList()
                : reads.log().marksOf(drawn)) {
            final ArrayList<Object> each = new ArrayList<Object>();
            each.add(mark.getKind());
            each.add(mark.getDatabase());
            each.add(mark.getSchema());
            each.add(mark.getName());
            each.add(Long.valueOf(mark.getNext()));
            marks.add(each);
        }
        final ArrayList<Object> history = new ArrayList<Object>();
        for (final LoadRecord record : load.getHistory()) {
            history.add(LoadRecordSnapshot.of(record));
        }
        final ArrayList<Object> answered = new ArrayList<Object>();
        for (final Row row : load.getAnswered()) {
            answered.add(new ArrayList<Object>(row.getValues()));
        }
        final ArrayList<Object> head = new ArrayList<Object>();
        head.add(Boolean.valueOf(load.isStored()));
        head.add(Integer.valueOf(drawn.size()));
        head.add(marks);
        head.add(new ArrayList<Object>((Collection<String>) load.getFiles()));
        head.add(history);
        head.add(answered);
        try {
            recorder.write(head, load.getRows());
        } catch (final IOException unwritten) {
            logger.warn("What a COPY loaded could not be written beside the write-ahead log; a checkpoint is to keep"
                + " it", unwritten);
            recorder = null;
        }
    }

    /** Whether the load is written for the log, so that no replay needs its files. */
    public boolean isRecorded() {
        return recorder != null;
    }

    /** The load's rows are stored in the statement's transaction. */
    public void stored() {
        if (!begun) {
            return;
        }
        if (recorder == null) {
            reads.noteUnread(RecordedReads.COPY);
            return;
        }
        reads.note(RecordedReads.COPY, recorder);
        // The rows are kept as they are: no file is read again.
        CheckpointDebt.settle();
        if (owedBefore) {
            CheckpointDebt.owe();
        }
    }

    /**
     * The COPY failed. A block that goes on after it replays the failure by reading the files again, until the
     * checkpoint it owes is written; one that waits for a lock runs again as if it had not begun.
     *
     * @param cause the failure
     */
    public void failed(final Throwable cause) {
        if (recorder != null) {
            recorder.discard();
        }
        if (begun && !(cause instanceof TableLockWait)) {
            reads.noteUnread(RecordedReads.COPY);
        }
    }
}
