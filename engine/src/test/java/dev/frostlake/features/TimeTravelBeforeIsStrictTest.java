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

package dev.frostlake.features;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * BEFORE a point reads the table as it stood until then, the change made at the point itself left out, where AT the
 * same point holds it (documented: BEFORE "specifies that the request refers to a point immediately preceding the
 * specified parameter"). So BEFORE the oldest instant the history still keeps asks for a version that is gone, and is
 * refused like a point outside the retention period, while AT that instant still reads. Each case runs where a
 * session's statements take turns and where they write in parallel.
 */
public class TimeTravelBeforeIsStrictTest {

    private ConcurrentDatabaseEngine engine;
    private SessionContext session;

    private void start(final boolean parallelWrites) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        session = engine.createSession();
        engine.execute("CREATE DATABASE tb", session);
        engine.execute("USE SCHEMA tb.PUBLIC", session);
    }

    @AfterEach
    public void tearDown() {
        if (engine != null) {
            engine.shutdown();
        }
    }

    /** Waits until the clock reads a later millisecond than it reads now. */
    private static void awaitLaterMillisecond() throws InterruptedException {
        final long now = System.currentTimeMillis();
        while (System.currentTimeMillis() <= now) {
            Thread.sleep(1);
        }
    }

    private String outcome(final String sql) {
        try {
            return String.valueOf(engine.executeQuery(sql, session).getRows().get(0).getValue(0));
        } catch (final RuntimeException refused) {
            return refused.getMessage();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void beforeAChangesInstantLeavesTheChangeOut(final boolean parallelWrites) throws InterruptedException {
        start(parallelWrites);
        engine.execute("CREATE TABLE c (a INT)", session);
        engine.execute("INSERT INTO c VALUES (1)", session);
        // A point is read to the millisecond, so each change is given a millisecond of its own.
        awaitLaterMillisecond();
        engine.execute("INSERT INTO c VALUES (2)", session);
        final String changed = "(TIMESTAMP => TO_TIMESTAMP_LTZ(" + outcome("SELECT SYSTEM$LAST_CHANGE_COMMIT_TIME('c')")
            + ", 9))";
        awaitLaterMillisecond();
        engine.execute("INSERT INTO c VALUES (3)", session);
        assertEquals("2", outcome("SELECT COUNT(*) FROM c AT" + changed));
        assertEquals("1", outcome("SELECT COUNT(*) FROM c BEFORE" + changed));
        assertEquals("3", outcome("SELECT COUNT(*) FROM c"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void beforeTheOldestKeptInstantIsRefusedWhileAtItStillReads(final boolean parallelWrites) {
        start(parallelWrites);
        engine.execute("CREATE TABLE e (a INT)", session);
        final List<Long> writtenAt = new ArrayList<>();
        for (int i = 1; i <= 260; i++) {
            engine.execute("INSERT INTO e VALUES (" + i + ")", session);
            // The instant of the write, to the millisecond a version is kept under.
            writtenAt.add(Long.valueOf(Long.parseLong(outcome("SELECT SYSTEM$LAST_CHANGE_COMMIT_TIME('e')"))
                / 1_000_000L));
        }
        final String refusal = "Time travel data is not available for table E. The requested time is either beyond"
            + " the allowed time travel period or before the object creation time.";
        // The oldest instant the history kept: the first one a read AT answers.
        String oldest = null;
        for (final Long instant : writtenAt) {
            final String point = "(TIMESTAMP => TO_TIMESTAMP_LTZ(" + instant + ", 3))";
            if (!refusal.equals(outcome("SELECT COUNT(*) FROM e AT" + point))) {
                oldest = point;
                break;
            }
        }
        assertNotNull(oldest, "some instant is kept");
        // The table as it stood before that instant is a version the history dropped.
        assertEquals(refusal, outcome("SELECT COUNT(*) FROM e BEFORE" + oldest));
        assertEquals("260", outcome("SELECT COUNT(*) FROM e"));
    }
}
