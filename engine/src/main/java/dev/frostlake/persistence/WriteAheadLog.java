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

import dev.frostlake.BuildInfo;
import dev.frostlake.metastore.CounterDraw;
import dev.frostlake.metastore.SecretLiteralMask;
import dev.frostlake.security.StoredSecretCipher;
import dev.frostlake.storage.RecordedResult;
import dev.frostlake.transaction.WalStatementContext;

import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.StreamCorruptedException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Append-only write-ahead log — a logical (redo) log of committed transactions. Each committed transaction
 * is appended as ONE record (its mutating statements) and fsync'd before COMMIT returns, so a committed
 * transaction is durable atomically: a crash mid-append leaves a torn trailing record that replay discards,
 * so a transaction is recovered only when its whole record reached disk. Reading the log cuts such a record off the
 * file, and an append that fails partway takes back what it wrote, so a record appended later follows the last whole
 * one and is read back on every later start. On startup the engine replays the
 * records to rebuild state. This covers both autocommit statements (a one-statement record) and explicit
 * {@code BEGIN…COMMIT} blocks (a multi-statement record); a rolled-back transaction is never written.
 *
 * <p>A {@link WalRecordType#CHECKPOINT} marker records that a full state snapshot is durable; every record
 * before the last marker folds into that snapshot, so recovery loads the snapshot and replays only the
 * records after it, and the log can be {@link #truncateToCheckpoint truncated} to the marker to bound its
 * growth. The marker is the atomic pivot: a crash before it leaves an ignored orphan snapshot (no
 * double-apply), a crash after it recovers from the snapshot. See {@code docs/acid-snowflake-plan.md}.
 *
 * <p>Logical (statement) logging means replay RE-EXECUTES the SQL. What a statement computes at run time is put
 * back where the log can carry it: each statement's instant, the session it ran in and that session's context,
 * variables and parameters (see {@link WalStatementContext}), the values it drew from IDENTITY columns and
 * sequences, the stream its RANDOM, UUID_STRING and SAMPLE draw from, which the instant seeds, the rows it read by
 * RESULT_SCAN and from the query-history listings, and what CURRENT_SESSION, CURRENT_TRANSACTION and LAST_QUERY_ID
 * answered. A transaction's record is appended when it commits, after what other sessions committed while it was
 * open; each of its statements keeps how many records the log took between the statement and the commit, and the
 * replay runs it in that place, so it reads what it read when it first ran. Work a statement commits in a session of
 * its own — a task's run, an alert's evaluation, a pipe's load — is no part of its transaction: a statement a block
 * or a procedure runs to start it is logged at once in a record of its own, and the enclosing statement's replay does
 * not run it again.
 *
 * <p>A {@link WalRecordType#COUNTERS} record keeps where the sequences and IDENTITY columns a statement drew from
 * stood when it ended, for a statement whose draws no committed record may carry: one inside a transaction, which a
 * shutdown or a crash ends without a record, and one the log keeps no record of at all. The replay moves each counter
 * at least that far, so no value a client saw is handed out again.
 *
 * <p>A {@link WalRecordType#DYNAMIC_TABLE_REFRESH} record keeps what one refresh of a dynamic table published - the
 * rows that went and came - rather than the statement that asked for it, so a replay puts the rows in place without
 * running the table's query (see {@link LoggedRefreshRecord}).
 *
 * <p>A task's run and an alert's evaluation are logged by the statements they ran, each in a record of its own, and a
 * {@link WalRecordType#RUN} record for the row of their history and the state they leave the task or the alert in (see
 * {@link LoggedRun}); a replay runs no task and evaluates no alert.
 *
 * <p>The log lies in a directory of the name it is configured under, as the file {@code log}: a version of the engine
 * that kept the log in a file of that name cannot open it, and refuses to start rather than cut what it does not know.
 * A log such a version left is read where it is and moved into a directory once the start has succeeded (see
 * {@link #convert}). The file's header names its format and the version that wrote it, and a format this engine does not
 * know is refused with nothing changed. Whatever makes an earlier engine misread the log - a new kind of record, another
 * layout of one - raises the format; the header's first four fields stay where they are in every later one.
 *
 * <p>Each record is a frame: a byte that says whether it counts, its kind, its length and a checksum. A record whose
 * transaction then did not apply is taken back by that one byte, in place (see {@link #takeBack(long, long)}), which
 * asks the disk for no room and leaves every other record's place as it was.
 */
public class WriteAheadLog {

    private static final Logger logger = LoggerFactory.getLogger(WriteAheadLog.class);

    private static final int MAGIC = 0x53465731;          // "SFW1"
    /** v11: v10's file, whose checkpoints write the rows into files that several of them name. */
    private static final byte VERSION = 11;
    private static final byte VERSION_WITH_FRAMES = 10;       // appended to as it is, until a checkpoint raises it
    private static final byte VERSION_WITH_PRECISIONS = 9;   // still readable, as every version below it is
    private static final byte VERSION_WITH_DECFLOATS = 8;    // still readable; its temporal variables replay at 9
    private static final byte VERSION_WITH_FIRST_START = 7;   // still readable; its DECFLOATs replay as NUMBERs
    private static final byte VERSION_WITH_ANSWERS = 6;   // still readable; its first start is its first record's
    private static final byte VERSION_WITH_STATE = 5;     // still readable; its identities answer as they do now
    private static final byte VERSION_WITH_CONTEXT = 4;   // still readable; its statements replay where logged
    private static final byte VERSION_WITH_INSTANT = 3;   // still readable; its records replay in one session
    private static final byte VERSION_WITHOUT_INSTANT = 2;   // still readable; those records replay at the wall clock
    /** The file of the log in the directory of its configured name. */
    private static final String FILE = "log";
    /** What a record's frame holds before the record: whether it counts, its kind, its length and its checksum. */
    private static final int FRAME_BYTES = 2 + Integer.BYTES + Integer.BYTES;
    /** A record that counts. */
    private static final byte STANDS = 1;
    /** A record taken back: its transaction did not apply, though the log had taken it. */
    private static final byte TAKEN_BACK = 2;
    private static final byte REC_TRANSACTION = 1;
    /** Sentinel for "this record recorded no instant" — replay falls back to the wall clock. */
    private static final long NO_INSTANT = Long.MIN_VALUE;
    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    /** False while reading a v2 log, whose transaction records have no instant field. */
    private boolean readsInstants = true;
    /** False while reading a log before v4, whose statements carry no context. */
    private boolean readsContexts = true;
    /** False while reading a log before v5, whose contexts carry no session state, results or place. */
    private boolean readsStatementState = true;
    /** False while reading a log before v6, whose contexts carry no identity answers. */
    private boolean readsAnswers = true;
    /** False while reading a log before v8, whose contexts name no variable a SET gave a DECFLOAT. */
    private boolean readsDecfloatVariables = true;
    /** False while reading a log before v9, whose contexts keep no precision of a time or a timestamp variable. */
    private boolean readsVariablePrecisions = true;
    /** Whether the record read last was torn: the file ended inside it. */
    private boolean readTorn;
    /** Whether the last read stopped at a record that is damaged, or of a kind no former version knew. */
    private boolean readUnknown;
    /** What the reads since the last {@link #takeSetAside} set aside; see {@link #setAside}. */
    private final List<String> setAside = new ArrayList<>();
    private static final int ZERO_SCAN_BYTES = 1 << 16;
    private static final byte REC_CHECKPOINT = 2;
    /** Where counters stood once a statement drew from them (see {@link CounterMark}). */
    private static final byte REC_COUNTERS = 3;
    /** A refresh of a secondary database, whose applied content lies in a file beside the log. */
    private static final byte REC_REPLICA_REFRESH = 4;
    /** What a refresh of a dynamic table published. */
    private static final byte REC_DYNAMIC_TABLE_REFRESH = 5;
    /** What a task's run or an alert's evaluation left beside what its statements changed. */
    private static final byte REC_RUN = 6;
    /** What a failure says beside its own words when the log could not be put right again. */
    private static final String UNCERTAIN = "; the write-ahead log could not be corrected either, so whether the work is"
        + " there after a restart is not certain, and nothing more is logged until it can be corrected";
    private static final int MAX_STRING_BYTES = 1 << 28;  // 256 MB sanity cap — a larger length means a torn record

    /** The name the log is configured under: the directory it lies in, or a former version's file. */
    private final Path named;
    /** The log's file. */
    private Path path;
    /** Whether the file is a former version's, which {@link #convert} moves into this one's form. */
    private boolean former;
    /** How long the file's header is. */
    private long headerBytes;
    /** How often the file was written anew, which tells whether a record still lies where it was appended. */
    private long rewrites;
    /** Where an append that failed began which could not be cut off yet, or -1: nothing is appended behind it. */
    private long uncut = -1L;
    /** Where records lie that could not be taken back yet. */
    private final List<Long> untaken = new ArrayList<>();
    private FileOutputStream fileOut;
    private DataOutputStream out;
    /** The marker appended last by this engine and where in the file it begins; null before the first. */
    private String markerRef;
    private long markerStart;
    /** Where the last checkpoint's marker ends in the file, or the header where there is none. */
    private long markerEnd;
    /** The bytes of the files beside the log that its records since the last marker name. */
    private long besideSinceMarker;
    /** What a recovery from the last checkpoint reads, asked by threads that do not wait for an append. */
    private volatile long bytesSinceCheckpoint;
    /** Set once the log is closed for good: the file may be another engine's from then on. */
    private boolean closed;
    /**
     * When the engine that began the log first started, which its header keeps: the instant the engine's built-in
     * objects were created at, which a restart with no checkpoint to read stamps them with again.
     */
    private Instant firstStart;
    /** What a statement that sets a secret is written under; null where the engine has no key. */
    private final StoredSecretCipher cipher;

    public WriteAheadLog(final Path path) throws IOException {
        this(path, Instant.now());
    }

    /**
     * Opens the log at a path, beginning it when there is none.
     *
     * @param path        the log's file
     * @param engineStart the opening engine's start, which a log begun now keeps as its first start
     * @throws IOException when the log cannot be read or written
     */
    public WriteAheadLog(final Path path, final Instant engineStart) throws IOException {
        this(path, engineStart, null);
    }

    /**
     * Opens the log at a path, beginning it when there is none, writing the statements that set a secret under a
     * key.
     *
     * @param path        the log's file
     * @param engineStart the opening engine's start, which a log begun now keeps as its first start
     * @param cipher      what such statements are written under, or null to write them as they are
     * @throws IOException when the log cannot be read or written
     */
    public WriteAheadLog(final Path path, final Instant engineStart, final StoredSecretCipher cipher)
            throws IOException {
        this.named = path;
        this.cipher = cipher;
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        finishMove();
        this.path = fileOf(path);
        if (!Files.exists(path)) {
            this.firstStart = engineStart;
            beginIn(Collections.<WalRecord>emptyList());
        } else {
            this.former = !Files.isDirectory(path);
            requireKnown();
            beginAgainOverTornHeader();
            final Instant written = writtenFirstStart();
            this.firstStart = written != null ? written : engineStart;
            if (former && written == null) {
                // The log of an engine that kept no first start: its first record's instant is the earliest it tells.
                this.firstStart = firstRecordInstant(readAll(), engineStart);
            }
        }
        if (!former) {
            openForAppend();
            markerEnd = headerBytes;
        }
    }

    /**
     * The file the log configured under a name lies in: in the directory of that name, or that name itself for a former
     * version's log.
     *
     * @param named the configured name
     * @return the file, whether or not there is one
     */
    public static Path fileOf(final Path named) {
        return Files.isDirectory(named) ? named.resolve(FILE) : named;
    }

    private Path sibling(final String suffix) {
        return named.resolveSibling(named.getFileName() + suffix);
    }

    /**
     * Ends the move of a former version's log into this version's form that a crash interrupted between its two
     * renames: the log written anew is whole by then.
     */
    private void finishMove() throws IOException {
        final Path old = sibling(".former");
        final Path written = sibling(".new");
        if (!Files.exists(old)) {
            return;
        }
        if (!Files.exists(named)) {
            Files.move(Files.exists(written.resolve(FILE)) ? written : old, named, StandardCopyOption.ATOMIC_MOVE);
            DurableFiles.syncDirectory(named.toAbsolutePath().getParent());
        }
        Files.deleteIfExists(old);
    }

    /**
     * Refuses a file that is no log, or one of a format only a later version reads, before anything is written.
     *
     * @throws LaterLogException for a later version's
     */
    private void requireKnown() throws IOException {
        if (!Files.exists(path)) {
            throw new IOException(named + " is a directory and holds no write-ahead log. Nothing was changed.");
        }
        final int version = versionIn(named);
        if (version < 0) {
            throw new IOException(named + " is not a write-ahead log of Frostlake. Nothing was changed.");
        }
        if (version > VERSION) {
            throw new LaterLogException(named + " has format " + version + ", written by Frostlake " + writerIn(named)
                + "; this is Frostlake " + BuildInfo.version() + ", which reads formats up to " + VERSION
                + ". Start it with the version that wrote it or a later one. Nothing was changed.");
        }
    }

    /**
     * Moves a former version's log into this version's form; nothing for one that has it. Until then the log is as the
     * former version left it, so a start that is refused leaves it to that version. A crash on the way leaves the one or
     * the other.
     *
     * @throws IOException when it cannot be written
     */
    public synchronized void convert() throws IOException {
        if (!former) {
            return;
        }
        final boolean interrupted = InterruptHold.take();
        try {
            beginIn(readAll());
            openForAppend();
            readAll();
        } finally {
            InterruptHold.giveBack(interrupted);
        }
    }

    /** Writes the log into a directory of its configured name, which takes the place of a former version's file. */
    private void beginIn(final List<WalRecord> records) throws IOException {
        final Path written = sibling(".new");
        Files.createDirectories(written);
        final Path file = written.resolve(FILE);
        writeAnew(file, records);
        DurableFiles.syncDirectory(written);
        final Path old = sibling(".former");
        if (former) {
            Files.move(named, old, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }
        Files.move(written, named, StandardCopyOption.ATOMIC_MOVE);
        DurableFiles.syncDirectory(named.toAbsolutePath().getParent());
        Files.deleteIfExists(old);
        path = fileOf(named);
        former = false;
    }

    /**
     * When the engine that began the log first started: what a restart with no checkpoint stamps the built-in objects
     * with.
     *
     * @return the instant
     */
    public synchronized Instant firstStart() {
        return firstStart;
    }

    /**
     * How many bytes a recovery that begins at the last checkpoint reads of the log and of the files its records name:
     * what a checkpoint written now would spare the next start.
     *
     * @return the bytes, 0 right after a checkpoint
     */
    public long bytesSinceCheckpoint() {
        return bytesSinceCheckpoint;
    }

    /**
     * Counts a file beside the log that a record appended since the last checkpoint names (see
     * {@link #bytesSinceCheckpoint}).
     *
     * @param bytes its size
     */
    public synchronized void noteBeside(final long bytes) {
        besideSinceMarker += bytes;
        bytesSinceCheckpoint += bytes;
    }

    /** What the log holds since the last checkpoint, once its file has changed. */
    private void noteLength() throws IOException {
        bytesSinceCheckpoint = Math.max(0L, Files.size(path) - markerEnd) + besideSinceMarker;
    }

    /**
     * The version a file's header names.
     *
     * @param named the log's configured name
     * @return the version, 0 for a file that is missing or cannot be opened, or whose header a crash tore, or -1 for
     *     one that is no write-ahead log
     * @throws IOException when the file cannot be read
     */
    static int versionIn(final Path named) throws IOException {
        final Path file = fileOf(named);
        if (!Files.isRegularFile(file) || !Files.isReadable(file) || Files.size(file) < Integer.BYTES + 1L) {
            return 0;
        }
        try (DataInputStream in = new DataInputStream(new FileInputStream(file.toFile()))) {
            return in.readInt() == MAGIC ? in.readUnsignedByte() : -1;
        }
    }

    /**
     * The version of the engine that wrote a log's header.
     *
     * @param named the log's configured name
     * @return the version, or words for one the header does not name
     * @throws IOException when the file cannot be read
     */
    static String writerIn(final Path named) throws IOException {
        try (DataInputStream in = new DataInputStream(new FileInputStream(fileOf(named).toFile()))) {
            in.readInt();
            if (in.readUnsignedByte() < VERSION_WITH_FRAMES) {
                return "of a former version";
            }
            in.readLong();
            final byte[] writer = new byte[in.readUnsignedShort()];
            in.readFully(writer);
            return new String(writer, StandardCharsets.UTF_8);
        } catch (final EOFException torn) {
            return "of an unknown version";
        }
    }

    /** The newest version of a log this engine reads. */
    static int newestVersion() {
        return VERSION;
    }

    /** The first start a header from v7 on keeps, or null for a log with no such header. */
    private Instant writtenFirstStart() throws IOException {
        if (!Files.exists(path) || Files.size(path) < Integer.BYTES + 1L + Long.BYTES) {
            return null;
        }
        try (DataInputStream in = new DataInputStream(new FileInputStream(path.toFile()))) {
            if (in.readInt() != MAGIC || in.readUnsignedByte() < VERSION_WITH_FIRST_START) {
                return null;
            }
            return instantFrom(in.readLong());
        }
    }

    /**
     * Begin the log again when a crash tore its header before the header was whole: nothing can have been logged
     * after it, and a record appended behind the torn bytes would be read as the rest of the header.
     */
    private void beginAgainOverTornHeader() throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        final long size = Files.size(path);
        if (size == 0L) {
            return;
        }
        boolean torn = size < Integer.BYTES + 1L;
        if (!torn) {
            try (DataInputStream in = new DataInputStream(new FileInputStream(path.toFile()))) {
                in.readInt();
                final int version = in.readUnsignedByte();
                torn = version >= VERSION_WITH_FIRST_START && size < Integer.BYTES + 1L + Long.BYTES;
                if (!torn && version >= VERSION_WITH_FRAMES) {
                    in.readLong();
                    in.readFully(new byte[in.readUnsignedShort()]);
                }
            } catch (final EOFException inWriter) {
                torn = true;
            }
        }
        if (torn) {
            cutAt(0L);
        }
    }

    /** Cut the log's file back to its first {@code end} bytes, forced to disk, when it is longer. */
    void cutAt(final long end) throws IOException {
        // Through no channel: one is closed under a thread that is interrupted, and the cut is what keeps the next
        // record behind the last whole one.
        try (RandomAccessFile file = new RandomAccessFile(path.toFile(), "rw")) {
            if (file.length() > end) {
                logger.warn("Cutting {} torn bytes off the end of the write-ahead log at {}", file.length() - end,
                    path);
                file.setLength(end);
                file.getFD().sync();
            }
        }
    }

    /**
     * Appends one record and forces it to disk. An append that fails partway is cut off again, so the next one follows
     * the last whole record; one that cannot be cut off leaves the log taking nothing more until it is, for it may be
     * whole.
     *
     * @param kind the record's kind
     * @param body the record
     * @return where it begins in the file
     * @throws IOException when the log cannot be written, or is closed
     */
    private long append(final byte kind, final byte[] body) throws IOException {
        if (closed) {
            throw new IOException("the log is closed");
        }
        final boolean interrupted = InterruptHold.take();
        try {
            convert();
            settle(kind != REC_CHECKPOINT);
            // Asked of the file's name and not of the append stream's channel, which the platform closes for good, and
            // the stream with it, when the asking thread's interrupt flag is set.
            final long start = Files.size(path);
            try {
                writeFrame(out, STANDS, kind, body);
                out.flush();
                force(fileOut);
                noteLength();
                return start;
            } catch (final IOException | RuntimeException | Error failed) {
                out = new DataOutputStream(new BufferedOutputStream(fileOut));
                uncut = start;
                try {
                    settle(false);
                } catch (final IOException left) {
                    final IOException uncertain = new IOException(failed.getMessage() + UNCERTAIN, failed);
                    uncertain.addSuppressed(left);
                    throw uncertain;
                }
                throw failed;
            }
        } finally {
            InterruptHold.giveBack(interrupted);
        }
    }

    /** Forces what was written to the file to disk. */
    void force(final FileOutputStream file) throws IOException {
        file.getFD().sync();
    }

    /**
     * Cuts off what a failed append left, and takes back the records that could not be when their transactions did not
     * apply: nothing is appended behind either while it stands, for a restart would read it.
     *
     * @param withRecords whether the records are asked for too; a checkpoint's marker takes them out by itself
     * @throws IOException when the disk still refuses
     */
    private void settle(final boolean withRecords) throws IOException {
        if (uncut >= 0L) {
            cutAt(uncut);
            uncut = -1L;
        }
        while (withRecords && !untaken.isEmpty()) {
            markTakenBack(untaken.get(0).longValue());
            untaken.remove(0);
        }
    }

    /**
     * Takes back a record whose transaction did not apply after all: a replay passes over it. One byte is written in
     * place, which needs no room on the disk. Where even that fails the log takes nothing more until it succeeds, here
     * or in a checkpoint, whose marker leaves the record behind.
     *
     * @param start   where the record begins, as its append answered
     * @param written how often the file had been written anew then (see {@link #rewrites})
     * @throws IOException when the record still stands, so that a restart now would bring its transaction back
     */
    public synchronized void takeBack(final long start, final long written) throws IOException {
        if (written != rewrites) {
            return;   // a checkpoint's marker came behind it, and the file was written anew from the marker on
        }
        final boolean interrupted = InterruptHold.take();
        try {
            markTakenBack(start);
        } catch (final IOException | RuntimeException refused) {
            untaken.add(Long.valueOf(start));
            throw new IOException(refused.getMessage() + UNCERTAIN, refused);
        } finally {
            InterruptHold.giveBack(interrupted);
        }
    }

    /** Writes the byte that takes a record back. */
    void markTakenBack(final long start) throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(path.toFile(), "rw")) {
            file.seek(start);
            file.write(TAKEN_BACK);
            file.getFD().sync();
        }
    }

    /**
     * How often the file was written anew, which {@link #takeBack} asks for beside a record's place.
     *
     * @return the count
     */
    public synchronized long rewrites() {
        return rewrites;
    }

    /**
     * Whether the log may hold something that failed and could not be taken back: a restart now may bring it back.
     *
     * @return whether it may
     */
    public synchronized boolean holdsFailed() {
        return uncut >= 0L || !untaken.isEmpty();
    }

    /** The earliest instant an older log's records tell, or the fallback when none tells one. */
    private static Instant firstRecordInstant(final List<WalRecord> records, final Instant fallback) {
        for (final WalRecord rec : records) {
            if (rec.getType() == WalRecordType.TRANSACTION && rec.getStatementInstant(0) != null) {
                return rec.getStatementInstant(0);
            }
        }
        return fallback;
    }

    private void openForAppend() throws IOException {
        final boolean needHeader = !Files.exists(path) || Files.size(path) == 0L;
        this.fileOut = new FileOutputStream(path.toFile(), true);   // append, never truncate
        this.out = new DataOutputStream(new BufferedOutputStream(fileOut));
        if (needHeader) {
            writeHeader(out);
            out.flush();
            fileOut.getFD().sync();
        } else {
            headerBytes = headerLength(writerIn(named).getBytes(StandardCharsets.UTF_8));
        }
    }

    private static long headerLength(final byte[] writer) {
        return Integer.BYTES + 1L + Long.BYTES + Short.BYTES + writer.length;
    }

    /** The header: what tells a log, its format, its first start and the version that wrote it. */
    private void writeHeader(final DataOutputStream o) throws IOException {
        final byte[] writer = BuildInfo.version().getBytes(StandardCharsets.UTF_8);
        o.writeInt(MAGIC);
        o.writeByte(VERSION);
        o.writeLong(toNanos(firstStart));
        o.writeShort(writer.length);
        o.write(writer);
        headerBytes = headerLength(writer);
    }

    /** One record's frame, and the record. */
    private static void writeFrame(final DataOutputStream o, final byte state, final byte kind, final byte[] body)
            throws IOException {
        o.writeByte(state);
        o.writeByte(kind);
        o.writeInt(body.length);
        o.writeInt(checksum(kind, body));
        o.write(body);
    }

    private static int checksum(final int kind, final byte[] body) {
        final CRC32 crc = new CRC32();
        crc.update(kind);
        crc.update(body, 0, body.length);
        return (int) crc.getValue();
    }

    /**
     * Append one committed transaction's statements as a single record and force it to disk — the fsync is
     * the durability point, and writing the whole record under one fsync makes the transaction atomic on
     * recovery. No-op for a null/empty statement list (a read-only transaction logs nothing).
     */
    public synchronized void appendTransaction(final List<String> statements) throws IOException {
        appendTransaction(statements, Collections.<Instant>emptyList());
    }

    /**
     * As {@link #appendTransaction(List)}, recording what these statements called "now" so replay can
     * put it back instead of resolving CURRENT_TIMESTAMP to the recovery time.
     */
    public synchronized void appendTransaction(final List<String> statements,
                                               final List<Instant> statementInstants)
            throws IOException {
        appendTransaction(statements, statementInstants, Collections.<WalStatementContext>emptyList());
    }

    /**
     * As {@link #appendTransaction(List, List)}, recording what each statement ran under so replay can put it back
     * (see {@link WalStatementContext}).
     *
     * @return where the record begins, which {@link #takeBack} takes, or -1 where nothing was appended
     */
    public synchronized long appendTransaction(final List<String> statements,
                                               final List<Instant> statementInstants,
                                               final List<WalStatementContext> statementContexts)
            throws IOException {
        if (statements == null || statements.isEmpty()) {
            return -1L;
        }
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeTransaction(new DataOutputStream(body), WalRecord.transaction(statements,
            statementInstants == null ? Collections.<Instant>emptyList() : statementInstants,
            statementContexts == null ? Collections.<WalStatementContext>emptyList() : statementContexts));
        return append(REC_TRANSACTION, body.toByteArray());
    }

    /** One transaction record in the current version's layout: per statement its instant, context and text. */
    private void writeTransaction(final DataOutputStream o, final WalRecord rec) throws IOException {
        o.writeInt(rec.getStatements().size());
        for (int i = 0; i < rec.getStatements().size(); i++) {
            final Instant instant = rec.getStatementInstant(i);
            o.writeLong(instant == null ? NO_INSTANT : toNanos(instant));
            writeContext(o, rec.getStatementContext(i));
            final String statement = rec.getStatements().get(i);
            writeString(o, SecretLiteralMask.holdsSecret(statement) ? StoredSecretCipher.protect(cipher, statement)
                : statement);
        }
    }

    private static void writeContext(final DataOutputStream o, final WalStatementContext context) throws IOException {
        o.writeBoolean(context != null);
        if (context == null) {
            return;
        }
        writeNullable(o, context.getSession());
        writeNullable(o, context.getUser());
        writeNullable(o, context.getRole());
        o.writeInt(context.getActiveRoles().size());
        for (final String active : context.getActiveRoles()) {
            writeString(o, active);
        }
        writeNullable(o, context.getDatabase());
        writeNullable(o, context.getSchema());
        writeNullable(o, context.getQueryId());
        o.writeInt(context.getDraws().size());
        for (final CounterDraw draw : context.getDraws()) {
            writeString(o, draw.getCounter());
            o.writeLong(draw.getValue());
        }
        o.writeInt(context.getLag());
        writeState(o, context.getVariables(), context.getUnkeptVariables());
        writeState(o, context.getParameters(), context.getUnkeptParameters());
        final List<RecordedResult> results = context.getResults();
        o.writeInt(results.size());
        for (final RecordedResult result : results) {
            writeValue(o, result == null ? null : WalValues.bytesOf(result));
        }
        final Map<String, List<String>> answers = context.getAnswers();
        o.writeInt(answers.size());
        for (final Map.Entry<String, List<String>> identity : answers.entrySet()) {
            writeString(o, identity.getKey());
            o.writeInt(identity.getValue().size());
            for (final String value : identity.getValue()) {
                writeNullable(o, value);
            }
        }
        o.writeBoolean(context.isRunsLoggedApart());
        final Set<String> decfloats = context.getDecfloatVariables();
        o.writeBoolean(decfloats != null);
        if (decfloats != null) {
            o.writeInt(decfloats.size());
            for (final String name : decfloats) {
                writeString(o, name);
            }
        }
        final Map<String, Integer> precisions = context.getVariablePrecisions();
        o.writeBoolean(precisions != null);
        if (precisions != null) {
            o.writeInt(precisions.size());
            for (final Map.Entry<String, Integer> precision : precisions.entrySet()) {
                writeString(o, precision.getKey());
                o.writeInt(precision.getValue().intValue());
            }
        }
    }

    /**
     * A session's variables or parameters, each by name with its value, or as one the log cannot keep: a value
     * serialization does not write, or one the context itself could not keep.
     */
    private static void writeState(final DataOutputStream o, final Map<String, Object> values,
                                   final Set<String> unkept) throws IOException {
        o.writeBoolean(values != null);
        if (values == null) {
            return;
        }
        o.writeInt(values.size() + unkept.size());
        for (final Map.Entry<String, Object> entry : values.entrySet()) {
            writeString(o, entry.getKey());
            writeValue(o, WalValues.bytesOf(entry.getValue()));
        }
        for (final String name : unkept) {
            writeString(o, name);
            writeValue(o, null);
        }
    }

    /** A serialized value, or the mark of one not kept. */
    private static void writeValue(final DataOutputStream o, final byte[] bytes) throws IOException {
        o.writeBoolean(bytes != null);
        if (bytes != null) {
            o.writeInt(bytes.length);
            o.write(bytes);
        }
    }

    /** A serialized value's bytes, or null for one not kept. */
    private static byte[] readValue(final DataInputStream in) throws IOException {
        if (!in.readBoolean()) {
            return null;
        }
        final byte[] bytes = new byte[readCount(in)];
        in.readFully(bytes);
        return bytes;
    }

    private static WalStatementContext readContext(final DataInputStream in, final boolean withState,
                                                   final boolean withAnswers, final boolean withDecfloats,
                                                   final boolean withPrecisions)
            throws IOException {
        if (!in.readBoolean()) {
            return null;
        }
        final String session = readNullable(in);
        final String user = readNullable(in);
        final String role = readNullable(in);
        final List<String> activeRoles = new ArrayList<>();
        final int roles = readCount(in);
        for (int i = 0; i < roles; i++) {
            activeRoles.add(readString(in));
        }
        final String database = readNullable(in);
        final String schema = readNullable(in);
        final String queryId = readNullable(in);
        final List<CounterDraw> draws = new ArrayList<>();
        final int drawn = readCount(in);
        for (int i = 0; i < drawn; i++) {
            final String counter = readString(in);
            draws.add(new CounterDraw(counter, in.readLong()));
        }
        if (!withState) {
            return new WalStatementContext(session, user, role, activeRoles, database, schema, queryId, draws);
        }
        final int lag = in.readInt();
        final Set<String> unkeptVariables = new HashSet<>();
        final Map<String, Object> variables = readState(in, new LinkedHashMap<String, Object>(), unkeptVariables);
        final Set<String> unkeptParameters = new HashSet<>();
        final Map<String, Object> parameters = readState(in, new HashMap<String, Object>(), unkeptParameters);
        final List<RecordedResult> results = new ArrayList<>();
        final int read = readCount(in);
        for (int i = 0; i < read; i++) {
            final byte[] bytes = readValue(in);
            results.add(bytes == null ? null : recordedResult(bytes));
        }
        final Map<String, List<String>> answers = new LinkedHashMap<>();
        boolean runsLoggedApart = false;
        if (withAnswers) {
            final int identities = readCount(in);
            for (int i = 0; i < identities; i++) {
                final String identity = readString(in);
                final List<String> values = new ArrayList<>();
                final int answered = readCount(in);
                for (int j = 0; j < answered; j++) {
                    values.add(readNullable(in));
                }
                answers.put(identity, values);
            }
            runsLoggedApart = in.readBoolean();
        }
        Set<String> decfloats = null;
        if (withDecfloats && in.readBoolean()) {
            decfloats = new HashSet<>();
            final int named = readCount(in);
            for (int i = 0; i < named; i++) {
                decfloats.add(readString(in));
            }
        }
        Map<String, Integer> precisions = null;
        if (withPrecisions && in.readBoolean()) {
            precisions = new HashMap<>();
            final int kept = readCount(in);
            for (int i = 0; i < kept; i++) {
                final String name = readString(in);
                precisions.put(name, Integer.valueOf(in.readInt()));
            }
        }
        return new WalStatementContext(session, user, role, activeRoles, database, schema, queryId, draws,
            variables, parameters, unkeptVariables, unkeptParameters, results, answers, runsLoggedApart, -1L, lag)
            .withDecfloatVariables(decfloats).withVariablePrecisions(precisions);
    }

    /** A session's variables or parameters, into {@code into}, the names of those not kept into {@code unkept}. */
    private static Map<String, Object> readState(final DataInputStream in, final Map<String, Object> into,
                                                 final Set<String> unkept) throws IOException {
        if (!in.readBoolean()) {
            return null;
        }
        final int count = readCount(in);
        for (int i = 0; i < count; i++) {
            final String name = readString(in);
            final byte[] bytes = readValue(in);
            if (bytes == null) {
                unkept.add(name);
                continue;
            }
            try {
                into.put(name, WalValues.valueOf(bytes));
            } catch (final IOException unreadable) {
                logger.debug("A write-ahead log value of {} does not read back: {}", name, unreadable.getMessage());
                unkept.add(name);
            }
        }
        return into;
    }

    /** A result a statement read by RESULT_SCAN, or null when it does not read back. */
    private static RecordedResult recordedResult(final byte[] bytes) {
        try {
            final Object value = WalValues.valueOf(bytes);
            return value instanceof RecordedResult ? (RecordedResult) value : null;
        } catch (final IOException unreadable) {
            logger.debug("A write-ahead log result does not read back: {}", unreadable.getMessage());
            return null;
        }
    }

    private static void writeNullable(final DataOutputStream o, final String s) throws IOException {
        o.writeBoolean(s != null);
        if (s != null) {
            writeString(o, s);
        }
    }

    private static String readNullable(final DataInputStream in) throws IOException {
        return in.readBoolean() ? readString(in) : null;
    }

    private static int readCount(final DataInputStream in) throws IOException {
        final int count = in.readInt();
        if (count < 0 || count > MAX_STRING_BYTES) {
            throw new EOFException("implausible count " + count + " (torn record)");
        }
        return count;
    }

    /**
     * Append where counters stood once a statement drew from them, and force it to disk before the statement's
     * client sees what it drew. No-op for an empty list.
     *
     * @param marks the counters' marks
     * @throws IOException when the log cannot be written
     */
    public synchronized void appendCounters(final List<CounterMark> marks) throws IOException {
        if (marks == null || marks.isEmpty()) {
            return;
        }
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeCounters(new DataOutputStream(body), marks);
        append(REC_COUNTERS, body.toByteArray());
    }

    private static void writeCounters(final DataOutputStream o, final List<CounterMark> marks) throws IOException {
        o.writeInt(marks.size());
        for (final CounterMark mark : marks) {
            writeString(o, mark.getKind());
            writeString(o, mark.getDatabase());
            writeString(o, mark.getSchema());
            writeString(o, mark.getName());
            o.writeLong(mark.getNext());
        }
    }

    /**
     * Appends the record of a refresh of a secondary database and forces it to disk. The file it names is on disk
     * already: from here on a restart applies that content where the log reaches this record.
     *
     * @param database the secondary database's stored name
     * @param ref      the name of the file that holds the applied content
     * @throws IOException when the log cannot be written
     */
    public synchronized void appendReplicaRefresh(final String database, final String ref) throws IOException {
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeReplicaRefresh(new DataOutputStream(body), database, ref);
        append(REC_REPLICA_REFRESH, body.toByteArray());
    }

    private static void writeReplicaRefresh(final DataOutputStream o, final String database, final String ref)
            throws IOException {
        writeString(o, database);
        writeString(o, ref);
    }

    /**
     * Appends what a refresh of a dynamic table published and forces it to disk. A file the record names is on disk
     * already.
     *
     * @param refresh the refresh
     * @throws IOException when the log cannot be written, or is closed
     */
    public synchronized void appendDynamicTableRefresh(final LoggedRefreshRecord refresh) throws IOException {
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeDynamicTableRefresh(new DataOutputStream(body), refresh);
        append(REC_DYNAMIC_TABLE_REFRESH, body.toByteArray());
    }

    /**
     * Appends what a task's run or an alert's evaluation left beside what its statements changed, and forces it to
     * disk.
     *
     * @param run the run, as {@link LoggedRun#toBytes} writes it
     * @throws IOException when the log cannot be written, or is closed
     */
    public synchronized void appendRun(final byte[] run) throws IOException {
        final ByteArrayOutputStream body = new ByteArrayOutputStream(run.length + Integer.BYTES);
        writeRun(new DataOutputStream(body), run);
        append(REC_RUN, body.toByteArray());
    }

    private static void writeRun(final DataOutputStream o, final byte[] run) throws IOException {
        o.writeInt(run.length);
        o.write(run);
    }

    private static void writeDynamicTableRefresh(final DataOutputStream o, final LoggedRefreshRecord refresh)
            throws IOException {
        o.writeInt(refresh.getLag());
        writeNullable(o, refresh.getRowsRef());
        o.writeInt(refresh.getRefresh().length);
        o.write(refresh.getRefresh());
    }

    /**
     * Gives a log a former version wrote this version's number, forced to disk, before a marker names a checkpoint only
     * this version reads: the former one then refuses the log by its number rather than fail at the checkpoint.
     */
    private void raiseVersion() throws IOException {
        convert();
        if (versionIn(named) >= VERSION) {
            return;
        }
        try (RandomAccessFile file = new RandomAccessFile(path.toFile(), "rw")) {
            file.seek(Integer.BYTES);
            file.writeByte(VERSION);
            file.getFD().sync();
        }
    }

    /** Append a checkpoint marker referencing a durable state snapshot, and force it to disk. */
    public synchronized void appendCheckpoint(final String checkpointRef) throws IOException {
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeString(new DataOutputStream(body), checkpointRef);
        raiseVersion();
        final long start = append(REC_CHECKPOINT, body.toByteArray());
        markerRef = checkpointRef;
        markerStart = start;
        markerEnd = Files.size(path);
        besideSinceMarker = 0L;
        // Everything before the marker is behind it, whether or not it applied.
        untaken.clear();
        noteLength();
    }

    /**
     * All records in order (for replay); empty if the log doesn't exist yet or has only the header. A torn
     * trailing record left by a crash mid-append is discarded, so only fully-written, fsync'd records are
     * returned, and is cut off the file, so the records appended after this read follow the last whole one. So is a
     * record that stops being readable before the end of the file (a zero-filled tail, or damage, which is first kept
     * in a copy beside the log; see {@link #takeSetAside}): the reads stop there, and a record appended behind it would
     * never be read.
     *
     * @throws LaterLogException where a whole record is of a kind this engine does not know, with nothing changed
     */
    public synchronized List<WalRecord> readAll() throws IOException {
        // The read asks the file's channel where it stands, and may copy and cut the file.
        final boolean interrupted = InterruptHold.take();
        try {
            return readAllRecords();
        } finally {
            InterruptHold.giveBack(interrupted);
        }
    }

    /** {@link #readAll}'s work. */
    private List<WalRecord> readAllRecords() throws IOException {
        final List<WalRecord> records = new ArrayList<>();
        if (!Files.exists(path) || Files.size(path) == 0L) {
            return records;
        }
        long whole;
        final boolean tornAtEnd;
        try (FileInputStream file = new FileInputStream(path.toFile());
             DataInputStream in = new DataInputStream(file)) {
            final int magic = in.readInt();
            if (magic != MAGIC) {
                throw new IOException(named + " is not a write-ahead log of Frostlake");
            }
            // v2 records carry no instant; v3 onwards prefix each statement with one, v4 with its context, v5
            // adds the session state, results and place to the context, and v6 its identities' answers and whether
            // its runs went to records of their own. A v7 header goes on with the engine's first start, v8 names
            // the variables a SET gave a DECFLOAT, and v9 keeps the precision a SET gave each time or timestamp
            // variable. From v10 on the header ends with its writer's version, and each record is a frame.
            final int version = in.readUnsignedByte();
            final boolean frames = version >= VERSION_WITH_FRAMES;
            readsInstants = version >= VERSION_WITH_INSTANT;
            readsContexts = version >= VERSION_WITH_CONTEXT;
            readsStatementState = version >= VERSION_WITH_STATE;
            readsAnswers = version >= VERSION_WITH_ANSWERS;
            readsDecfloatVariables = version >= VERSION_WITH_DECFLOATS;
            readsVariablePrecisions = version >= VERSION_WITH_PRECISIONS;
            if (version >= VERSION_WITH_FIRST_START) {
                try {
                    in.readLong();
                    if (frames) {
                        in.readFully(new byte[in.readUnsignedShort()]);
                    }
                } catch (final EOFException torn) {
                    return records;   // a header torn before its first start: nothing was logged after it
                }
            }
            // The reads go straight to the file, so its position is where the bytes read so far end.
            whole = file.getChannel().position();
            markerEnd = whole;
            readTorn = false;
            readUnknown = false;
            while (true) {
                final WalRecord rec = frames
                    ? readFrame(in, whole, file.getChannel().size() - file.getChannel().position())
                    : readFormerRecord(in);
                if (rec == null) {
                    break;   // clean end of log, or torn trailing record discarded
                }
                records.add(rec);
                whole = file.getChannel().position();
                if (rec.getType() == WalRecordType.CHECKPOINT) {
                    markerEnd = whole;
                }
            }
            // A record a crash tore is a whole record's beginning, so reading it runs into the end of the file.
            tornAtEnd = readTorn && file.getChannel().position() >= file.getChannel().size();
        }
        if (tornAtEnd) {
            cutAt(whole);
        } else if (readTorn || readUnknown) {
            // A record that stops being readable before the end of the file. Replay stops there, and so would every
            // later start: whatever is appended behind it is never read. A tail of zeros is what a crash leaves when
            // the file grew before its bytes were written, and holds nothing; anything else is kept in a copy beside
            // the log before it is cut off, so the records appended from now on follow the last readable one.
            if (!zerosFrom(whole)) {
                setAside(whole);
            }
            cutAt(whole);
        }
        noteLength();
        return records;
    }

    /** Whether the file holds only zero bytes from {@code from} to its end. */
    private boolean zerosFrom(final long from) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            channel.position(from);
            final ByteBuffer buffer = ByteBuffer.allocate(ZERO_SCAN_BYTES);
            while (true) {
                buffer.clear();
                final int read = channel.read(buffer);
                if (read < 0) {
                    return true;
                }
                for (int i = 0; i < read; i++) {
                    if (buffer.get(i) != 0) {
                        return false;
                    }
                }
            }
        }
    }

    /**
     * Copy the whole log beside it, forced to disk, before what follows its last readable record is cut off: the
     * bytes may still hold work a person can recover by hand. What was set aside is reported by {@link #takeSetAside}.
     */
    private void setAside(final long whole) throws IOException {
        final Path copy = keepCopy();
        final String told = "The write-ahead log at " + path + " holds an unreadable record at byte " + whole
            + "; the log is kept as it was in " + copy + " and cut there, so recovery replayed the records before it";
        logger.error(told);
        setAside.add(told);
    }

    /**
     * Copies the whole log beside it, forced to disk, under a name no file has: {@code wal.log.damaged}, then
     * {@code wal.log.damaged.1} and so on.
     *
     * @return the copy
     * @throws IOException when it cannot be written
     */
    public synchronized Path keepCopy() throws IOException {
        Path copy = sibling(".damaged");
        int n = 1;
        while (Files.exists(copy)) {
            copy = sibling(".damaged." + n);
            n++;
        }
        Files.copy(path, copy);
        DurableFiles.syncFile(copy);
        DurableFiles.syncDirectory(path.toAbsolutePath().getParent());
        return copy;
    }

    /**
     * What the reads of the log since the last call set aside: one message per unreadable record found before the
     * end of the file, naming the copy of the log kept beside it. Empty when every record was readable.
     *
     * @return the messages, oldest first
     */
    public synchronized List<String> takeSetAside() {
        final List<String> taken = new ArrayList<>(setAside);
        setAside.clear();
        return taken;
    }

    /** Epoch nanoseconds, the form the log stores an instant in. */
    private static long toNanos(final Instant instant) {
        return instant.getEpochSecond() * NANOS_PER_SECOND + instant.getNano();
    }

    /** Reconstruct a recorded instant, or null for a v2 record that carried none. */
    private static Instant instantFrom(final long nanos) {
        if (nanos == NO_INSTANT) {
            return null;
        }
        return Instant.ofEpochSecond(Math.floorDiv(nanos, NANOS_PER_SECOND),
                                    Math.floorMod(nanos, NANOS_PER_SECOND));
    }

    /**
     * Reads one record's frame and the record. A frame that runs over the end of the file is one a crash tore; so is one
     * that ends with the file and whose bytes do not match its checksum, since a file may grow before its bytes are
     * written. Any other that does not match is damage. A whole record this engine cannot tell the kind of, or the
     * layout of, was written by a later version: the read is refused, with nothing changed.
     *
     * @param in   the file, where the frame begins
     * @param at   that place
     * @param left how many bytes the file holds from there on
     * @return the record, or null where the log's readable records end
     */
    private WalRecord readFrame(final DataInputStream in, final long at, final long left) throws IOException {
        if (left <= 0L) {
            return null;
        }
        final int state = in.readUnsignedByte();
        if (state != STANDS && state != TAKEN_BACK) {
            readUnknown = true;
            return null;
        }
        if (left < FRAME_BYTES) {
            in.skipNBytes(left - 1L);
            readTorn = true;
            return null;
        }
        final int kind = in.readUnsignedByte();
        final int length = in.readInt();
        final int checksum = in.readInt();
        if (length < 0) {
            readUnknown = true;
            return null;
        }
        if (length > left - FRAME_BYTES) {
            in.skipNBytes(left - FRAME_BYTES);
            readTorn = true;
            return null;
        }
        final byte[] body = new byte[length];
        in.readFully(body);
        if (checksum(kind, body) != checksum) {
            // At the end of the file it is the crash's: the stream stands there, which tells a torn record.
            readTorn = true;
            return null;
        }
        if (state == TAKEN_BACK) {
            return WalRecord.takenBack();
        }
        final DataInputStream record = new DataInputStream(new ByteArrayInputStream(body));
        WalRecord read = null;
        try {
            read = readBody(kind, record);
        } catch (final EOFException | StreamCorruptedException otherLayout) {
            logger.debug("A write-ahead log record of kind {} does not read", kind, otherLayout);
        }
        if (read == null || record.available() > 0) {
            throw new LaterLogException(named + " holds a record at byte " + at + " that this version, Frostlake "
                + BuildInfo.version() + ", does not know (kind " + kind + "); the log was begun by Frostlake "
                + writerIn(named) + ". Start it with the latest version it was used with, or a later one. Nothing was"
                + " changed.");
        }
        return read;
    }

    /** Reads one record of a log before v10, or answers null where the log's readable records end. */
    private WalRecord readFormerRecord(final DataInputStream in) throws IOException {
        final int type = in.read();   // -1 at a clean end of file
        if (type < 0) {
            return null;
        }
        try {
            final WalRecord read = readBody(type, in);
            if (read == null) {
                logger.warn("Unknown write-ahead log record type {}; stopping replay here", type);
                readUnknown = true;
            }
            return read;
        } catch (final EOFException eof) {
            // Torn trailing record (crash mid-append): it was never fsync'd whole — discard it.
            logger.debug("Discarding a torn trailing write-ahead log record");
            readTorn = true;
            return null;
        }
    }

    /** Reads a record of a kind, or answers null for a kind this engine does not know. */
    private WalRecord readBody(final int type, final DataInputStream in) throws IOException {
        if (type == REC_TRANSACTION) {
            final int count = in.readInt();
            if (count < 0 || count > MAX_STRING_BYTES) {
                throw new EOFException("implausible statement count " + count + " (torn record)");
            }
            final List<String> statements = new ArrayList<>(count);
            final List<Instant> instants = new ArrayList<>(count);
            final List<WalStatementContext> contexts = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                instants.add(readsInstants ? instantFrom(in.readLong()) : null);
                contexts.add(readsContexts
                    ? readContext(in, readsStatementState, readsAnswers, readsDecfloatVariables,
                        readsVariablePrecisions) : null);
                statements.add(StoredSecretCipher.reveal(cipher, readString(in)));
            }
            return WalRecord.transaction(statements, instants, contexts);
        } else if (type == REC_CHECKPOINT) {
            return WalRecord.checkpoint(readString(in));
        } else if (type == REC_COUNTERS) {
            final int count = readCount(in);
            final List<CounterMark> marks = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                marks.add(new CounterMark(readString(in), readString(in), readString(in), readString(in),
                    in.readLong()));
            }
            return WalRecord.counters(marks);
        } else if (type == REC_REPLICA_REFRESH) {
            final String database = readString(in);
            return WalRecord.replicaRefresh(database, readString(in));
        } else if (type == REC_DYNAMIC_TABLE_REFRESH) {
            final int lag = in.readInt();
            final String rowsRef = readNullable(in);
            final byte[] refresh = new byte[readCount(in)];
            in.readFully(refresh);
            return WalRecord.dynamicTableRefresh(new LoggedRefreshRecord(lag, refresh, rowsRef));
        } else if (type == REC_RUN) {
            final byte[] run = new byte[readCount(in)];
            in.readFully(run);
            return WalRecord.run(run);
        }
        return null;
    }

    private static void writeString(final DataOutputStream o, final String s) throws IOException {
        final byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_STRING_BYTES) {
            throw new IOException("a text of " + bytes.length + " bytes is longer than the log keeps");
        }
        o.writeInt(bytes.length);
        o.write(bytes);
    }

    private static String readString(final DataInputStream in) throws IOException {
        final int len = in.readInt();
        if (len < 0 || len > MAX_STRING_BYTES) {
            throw new EOFException("implausible string length " + len + " (torn record)");
        }
        final byte[] bytes = new byte[len];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /**
     * Rewrite the log keeping only the records from the given checkpoint marker onward (inclusive), bounding
     * the log's growth after a checkpoint. The rewrite goes through a temp file + atomic rename so a crash
     * can't leave a half-written log. No-op if the marker isn't found.
     */
    public synchronized void truncateToCheckpoint(final String checkpointRef) throws IOException {
        final boolean interrupted = InterruptHold.take();
        try {
            truncateToMarker(checkpointRef);
        } finally {
            InterruptHold.giveBack(interrupted);
        }
    }

    /** {@link #truncateToCheckpoint}'s work. */
    private void truncateToMarker(final String checkpointRef) throws IOException {
        if (checkpointRef.equals(markerRef)) {
            cutBefore(markerStart);
            return;
        }
        final List<WalRecord> all = readAll();
        int idx = -1;
        for (int i = 0; i < all.size(); i++) {
            final WalRecord rec = all.get(i);
            if (rec.getType() == WalRecordType.CHECKPOINT && checkpointRef.equals(rec.getCheckpointRef())) {
                idx = i;
            }
        }
        if (idx < 0) {
            return;   // marker not found (shouldn't happen) — leave the log intact
        }
        rewrite(all.subList(idx, all.size()));
    }

    /**
     * Drops the records before a place in the file, which the log this engine has open knows it wrote a record at:
     * the bytes from there on are copied as they are, and what goes is not read.
     */
    private void cutBefore(final long from) throws IOException {
        try {
            out.close();   // close the current append stream before replacing the file underneath it
            final long before = headerBytes;
            final Path tmp = path.resolveSibling(path.getFileName() + ".compact");
            try (FileInputStream old = new FileInputStream(path.toFile());
                 FileOutputStream tmpFileOut = new FileOutputStream(tmp.toFile(), false);
                 DataOutputStream tmpOut = new DataOutputStream(new BufferedOutputStream(tmpFileOut))) {
                writeHeader(tmpOut);
                old.skipNBytes(from);
                old.transferTo(tmpOut);
                tmpOut.flush();
                tmpFileOut.getFD().sync();
            } catch (final IOException | RuntimeException failed) {
                headerBytes = before;
                throw failed;
            }
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            rewrites++;
            // The rename is durable once the directory naming the log is.
            DurableFiles.syncDirectory(path.toAbsolutePath().getParent());
            markerEnd -= from - headerBytes;
            markerStart = headerBytes;
        } catch (final IOException | RuntimeException failed) {
            reopenAfter(failed);
            throw failed;
        }
        openForAppend();
        noteLength();
    }

    private void rewrite(final List<WalRecord> keep) throws IOException {
        markerRef = null;
        try {
            out.close();   // close the current append stream before replacing the file underneath it
            final Path tmp = path.resolveSibling(path.getFileName() + ".compact");
            writeAnew(tmp, keep);
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            rewrites++;
            // The rename is durable once the directory naming the log is.
            DurableFiles.syncDirectory(path.toAbsolutePath().getParent());
        } catch (final IOException | RuntimeException failed) {
            // Reopened whether or not the rewrite went through: a log left closed failed every later append. The
            // rewrite's failure is the one reported; a reopen failing after it rides along as suppressed.
            reopenAfter(failed);
            throw failed;
        }
        openForAppend();
    }

    /** Writes a log of these records into a file, in this version's form, forced to disk. */
    private void writeAnew(final Path file, final List<WalRecord> records) throws IOException {
        try (FileOutputStream fileOutput = new FileOutputStream(file.toFile(), false);
             DataOutputStream o = new DataOutputStream(new BufferedOutputStream(fileOutput))) {
            writeHeader(o);
            for (final WalRecord rec : records) {
                writeRecord(o, rec);
            }
            o.flush();
            fileOutput.getFD().sync();
        }
    }

    private void writeRecord(final DataOutputStream o, final WalRecord rec) throws IOException {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final DataOutputStream body = new DataOutputStream(bytes);
        byte state = STANDS;
        final byte kind;
        switch (rec.getType()) {
            case TRANSACTION:
                kind = REC_TRANSACTION;
                writeTransaction(body, rec);
                break;
            case TAKEN_BACK:
                // Its place among the records counts still; what it held does not.
                state = TAKEN_BACK;
                kind = REC_TRANSACTION;
                break;
            case COUNTERS:
                kind = REC_COUNTERS;
                writeCounters(body, rec.getCounterMarks());
                break;
            case REPLICA_REFRESH:
                kind = REC_REPLICA_REFRESH;
                writeReplicaRefresh(body, rec.getReplicaDatabase(), rec.getReplicaRef());
                break;
            case DYNAMIC_TABLE_REFRESH:
                kind = REC_DYNAMIC_TABLE_REFRESH;
                writeDynamicTableRefresh(body, rec.getRefresh());
                break;
            case RUN:
                kind = REC_RUN;
                writeRun(body, rec.getRun());
                break;
            case CHECKPOINT:
                kind = REC_CHECKPOINT;
                writeString(body, rec.getCheckpointRef());
                break;
            default:
                throw new IOException("no form for a record of type " + rec.getType());
        }
        writeFrame(o, state, kind, bytes.toByteArray());
    }

    /** Reopens the log after a failed rewrite, a failure to reopen kept as suppressed on the rewrite's own. */
    private void reopenAfter(final Exception failed) {
        try {
            openForAppend();
        } catch (final IOException | RuntimeException reopen) {
            failed.addSuppressed(reopen);
        }
    }

    public synchronized void close() {
        if (!closed && holdsFailed()) {
            try {
                settle(true);
            } catch (final IOException left) {
                logger.error("The write-ahead log at {} still holds what failed to commit", named, left);
            }
        }
        closed = true;
        try {
            if (out != null) {
                out.close();
            }
        } catch (final IOException ignored) {
            // best-effort on shutdown
        }
    }
}
