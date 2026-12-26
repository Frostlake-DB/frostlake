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

import dev.frostlake.metastore.StatementAnswers;
import dev.frostlake.storage.Row;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * What a logged statement read of files the engine does not own - a stage's files, a script - goes to the write-ahead
 * log with the statement: the replay runs the statement again and hands it what it read, whatever became of the files
 * since. A record holds what is short itself; anything longer lies in a file beside the log that the record names,
 * written once, as the statement reads. The reads travel with the statement's answers (see {@link StatementAnswers}),
 * each kind's in the order they were made.
 *
 * <p>A read whose value could not be recorded holds its place all the same. Its statement owes a checkpoint, and a
 * replay before that checkpoint reads the files again.
 */
public final class RecordedReads {

    private static final Logger logger = LoggerFactory.getLogger(RecordedReads.class);

    /** A COPY's load. */
    public static final String COPY = "COPY";
    /** A query over staged files, followed by what tells it from another. */
    static final String STAGE = "STAGE ";
    /** A script EXECUTE IMMEDIATE FROM ran, followed by where it lay. */
    static final String SCRIPT = "SCRIPT ";

    private static final char IN_RECORD = 'I';
    private static final char IN_FILE = 'F';
    private static final String UNREAD = "?";

    /** Whether the calling thread records a statement of a block or a procedure that goes to the log by itself. */
    private static final ThreadLocal<Boolean> APART = new ThreadLocal<Boolean>();

    /** What the statement the calling thread runs read of stages so far: each scan's files as they were, its value. */
    private static final ThreadLocal<Map<String, String[]>> SCANS = new ThreadLocal<Map<String, String[]>>();

    private volatile ReadsLog log;

    RecordedReads() {
    }

    /**
     * Sets the log that keeps the reads.
     *
     * @param kept the log, or null for none
     */
    public void setLog(final ReadsLog kept) {
        this.log = kept;
    }

    /** The log that keeps the reads. */
    ReadsLog log() {
        return log;
    }

    /** Whether what the calling thread's statement reads goes to the log with it. */
    boolean records() {
        final ReadsLog kept = log;
        return kept != null && StatementAnswers.isRecording()
            && (Boolean.TRUE.equals(APART.get()) || kept.logsStatement());
    }

    /**
     * Begins recording a read.
     *
     * @return where it is written, or null where nothing is recorded
     */
    ReadRecorder begin() {
        return records() ? new ReadRecorder(log.files()) : null;
    }

    /**
     * Records a read whole. One the disk or a value of it refuses holds its place without its value.
     *
     * @param kind its kind
     * @param head what goes before its rows
     * @param rows its rows
     * @return whether the statement's record holds it; its statement owes a checkpoint otherwise
     */
    boolean record(final String kind, final ArrayList<Object> head, final List<Row> rows) {
        return recorded(kind, head, rows) != null;
    }

    /** {@link #record}, answering the value that stands for the read, or null where the record does not hold it. */
    String recorded(final String kind, final ArrayList<Object> head, final List<Row> rows) {
        final ReadRecorder recorder = begin();
        if (recorder == null) {
            return null;
        }
        try {
            recorder.write(head, rows);
        } catch (final IOException unwritten) {
            logger.warn("What a statement read could not be written beside the write-ahead log; a checkpoint is to"
                + " keep what it did", unwritten);
            noteUnread(kind);
            return null;
        }
        return note(kind, recorder);
    }

    /**
     * Notes a read a recorder holds, whole, as the statement's next of its kind.
     *
     * @param kind  its kind
     * @param whole the recorder
     * @return the value that stands for it
     */
    String note(final String kind, final ReadRecorder whole) {
        final String value = whole.file() == null
            ? IN_RECORD + Base64.getEncoder().encodeToString(whole.inRecord()) : IN_FILE + whole.ref();
        StatementAnswers.appendRead(kind, value);
        return value;
    }

    /**
     * Notes a read made before in the same statement once more.
     *
     * @param kind  its kind
     * @param value what {@link #note} answered
     */
    void noteAgain(final String kind, final String value) {
        StatementAnswers.appendRead(kind, value);
    }

    /**
     * Notes that a read of a kind took place whose value is not recorded.
     *
     * @param kind its kind
     */
    void noteUnread(final String kind) {
        if (records()) {
            StatementAnswers.appendRead(kind, UNREAD);
        }
    }

    /**
     * What a replayed statement first read next of a kind.
     *
     * @param kind   the kind
     * @param repeat whether a read past the last recorded one reads that one again
     * @return the read, which the caller closes; null where no replay runs or nothing was recorded
     */
    RecordedRead next(final String kind, final boolean repeat) {
        final String value = StatementAnswers.nextRead(kind, repeat);
        if (value == null || UNREAD.equals(value) || log == null) {
            return null;
        }
        try {
            return new RecordedRead(value.charAt(0) == IN_FILE ? log.files().open(value.substring(1))
                : new ByteArrayInputStream(Base64.getDecoder().decode(value.substring(1))));
        } catch (final IOException unread) {
            throw RecordedRead.unreadable(unread);
        }
    }

    /**
     * The value of a scan of the same files this statement made before, or null.
     *
     * @param kind  the scan's kind
     * @param files the files, as they are now
     */
    static String scanned(final String kind, final String files) {
        final Map<String, String[]> scans = SCANS.get();
        final String[] before = scans == null ? null : scans.get(kind);
        return before != null && before[0].equals(files) ? before[1] : null;
    }

    /** Keeps the value of a scan for {@link #scanned}. */
    static void keepScan(final String kind, final String files, final String value) {
        Map<String, String[]> scans = SCANS.get();
        if (scans == null) {
            scans = new HashMap<String, String[]>();
            SCANS.set(scans);
        }
        scans.put(kind, new String[] {files, value});
    }

    /** Forgets the scans kept: what is recorded next is another statement's, or was dropped. */
    public static void forgetScans() {
        SCANS.remove();
    }

    /**
     * Says whether the calling thread records a statement that goes to the log by itself.
     *
     * @param apart whether it does
     * @return what it did before, to be put back
     */
    static boolean recordApart(final boolean apart) {
        final boolean before = Boolean.TRUE.equals(APART.get());
        if (apart) {
            APART.set(Boolean.TRUE);
        } else {
            APART.remove();
        }
        forgetScans();
        return before;
    }

    /**
     * Drops the reads noted since the statement had made {@code count}: it runs again and reads again.
     *
     * @param count what {@link StatementAnswers#readsSoFar} answered
     */
    void dropAfter(final Map<String, Integer> count) {
        discard(StatementAnswers.dropReadsAfter(count));
        forgetScans();
    }

    /**
     * Lets the files go that hold the reads of a statement no record will name.
     *
     * @param answers what the statement recorded
     */
    public void discard(final Map<String, List<String>> answers) {
        final ReadsLog kept = log;
        if (kept == null) {
            return;
        }
        for (final String ref : StatementAnswers.readFiles(answers, IN_FILE)) {
            kept.files().discardNamed(ref);
        }
    }

    /**
     * The files that hold a statement's reads.
     *
     * @param answers what the statement recorded
     * @return the names a record gives them
     */
    public static List<String> filesOf(final Map<String, List<String>> answers) {
        return StatementAnswers.readFiles(answers, IN_FILE);
    }
}
