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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.io.Serializable;

/**
 * What a run of a task or an evaluation of an alert leaves beside the rows and objects its statements changed, as the
 * write-ahead log keeps it: the row of its history, and the state the task or the alert has after it. The statements
 * of the run have records of their own, so a replay runs those, puts this in place and runs no task.
 */
public final class LoggedRun implements Serializable {
    private static final long serialVersionUID = 1L;

    /** Whether it is an alert's evaluation rather than a task's run. */
    public boolean ofAlert;
    /** The database, the schema and the name the catalog holds the task or the alert under. */
    public String database;
    public String schema;
    public String name;
    /** Whether it is started. */
    public boolean started;
    /** The run, or null where only the task's state changed: the failures its graph counts. */
    public TaskExecutionSnapshot run;
    /** What the task's run gave its successors to read, or null. */
    public String returnValue;
    /** How many graph runs of the root failed in a row. */
    public int failedGraphRuns;
    /** Whether the task's last run is the one that suspended it. */
    public boolean lastRunSuspended;
    /** The alert's evaluation. */
    public AlertExecutionSnapshot evaluation;
    /** Whether the alert was suspended for its failures, or null. */
    public Boolean wasAutoSuspended;

    /**
     * The run as the log keeps it.
     *
     * @return the bytes
     */
    public byte[] toBytes() {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(this);
        } catch (final IOException inMemory) {
            throw new IllegalStateException(inMemory);
        }
        return bytes.toByteArray();
    }

    /**
     * Reads a run the log keeps.
     *
     * @param bytes what {@link #toBytes} answered
     * @return the run
     * @throws IOException when the bytes hold none this engine reads
     */
    public static LoggedRun of(final byte[] bytes) throws IOException {
        try (SavedObjectStream in = new SavedObjectStream(new ByteArrayInputStream(bytes))) {
            return (LoggedRun) in.readObject();
        } catch (final ClassNotFoundException unknown) {
            throw new IOException(unknown);
        }
    }
}
