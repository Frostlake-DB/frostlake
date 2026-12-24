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

package dev.frostlake.http.streaming;

import dev.frostlake.PreparingSession;
import dev.frostlake.SessionPreparation;

/**
 * What a streaming request does as it enters the engine, under what its first statement holds: it signs its user
 * in and takes its role, looks its pipe up as its role sees it, and places the session where the pipe's load reads
 * its names. Each was a statement the request waited for the engine with; done here the request waits once, and
 * the pipe it loads through is the pipe as it is while the load runs.
 *
 * <p>A request reads its rows before it enters, for the pipe the request before found. Where the pipe found here
 * is another - replaced, its table's columns changed, read otherwise by this role - nothing of the request runs:
 * the request reads its rows again for the pipe found, and enters again. Where the pipe or its table is not there
 * for the role, or the role or the user is refused, nothing runs either, and the request is answered the refusal.
 */
public final class StreamingEntry implements SessionPreparation {

    private final StreamingAccess access;
    private final StreamingGrant grant;
    private final String database;
    private final String schema;
    private final String pipeName;
    private final StreamingPipe expected;
    private final boolean places;

    private boolean entered;
    private StreamingPipe found;
    private boolean moved;
    private RuntimeException refused;
    private boolean pipeRefused;

    /**
     * An entry that lets the request in and looks no pipe up: for a request that reads a channel's state alone.
     *
     * @param access who requests are let in as
     * @param grant  who the request runs as
     */
    public StreamingEntry(final StreamingAccess access, final StreamingGrant grant) {
        this(access, grant, null, null, null, null, false);
    }

    /**
     * @param access   who requests are let in as
     * @param grant    who the request runs as
     * @param database the pipe's database, as the catalog spells it
     * @param schema   its schema
     * @param pipeName the pipe
     * @param expected the pipe the request read its rows for, or null where it reads them for the pipe found here
     * @param places   whether the session is placed where the pipe's load reads its names
     */
    public StreamingEntry(final StreamingAccess access, final StreamingGrant grant, final String database,
                          final String schema, final String pipeName, final StreamingPipe expected,
                          final boolean places) {
        this.access = access;
        this.grant = grant;
        this.database = database;
        this.schema = schema;
        this.pipeName = pipeName;
        this.expected = expected;
        this.places = places;
    }

    @Override
    public boolean prepare(final PreparingSession session) {
        entered = true;
        final StreamingSql sql = new StreamingSql(session);
        try {
            access.enter(sql, grant);
            if (pipeName == null) {
                return true;
            }
            try {
                found = StreamingPipe.resolve(sql, database, schema, pipeName);
            } catch (final StreamingRefusal gone) {
                pipeRefused = true;
                throw gone;
            }
            if (expected != null && !expected.sameAs(found)) {
                moved = true;
                return false;
            }
            if (places && found.scopeStatement() != null) {
                sql.run(found.scopeStatement());
            }
            return true;
        } catch (final StreamingRefusal | StreamingStatementFailure failed) {
            refused = failed;
            return false;
        }
    }

    /** Whether the request has entered the engine: its entry was made, whatever it found. */
    public boolean hasEntered() {
        return entered;
    }

    /**
     * Ends an entry that did not let the request's statement run.
     *
     * @throws StreamingRefusal          where the user, the role, the pipe or its table was refused
     * @throws StreamingStatementFailure where the session could not be placed
     * @throws StreamingPipeMoved        where the pipe found is not the one the rows were read for
     */
    public void settle() {
        if (refused != null) {
            throw refused;
        }
        if (moved) {
            throw new StreamingPipeMoved(found);
        }
    }

    /** Whether the entry was refused for its pipe: the pipe or its table is not there for the role. */
    public boolean isPipeRefused() {
        return pipeRefused;
    }

    /** The pipe as the entry found it, or null where it looked none up or found none. */
    public StreamingPipe found() {
        return found;
    }
}
