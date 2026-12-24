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

import dev.frostlake.BoundedWait;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.transaction.OptimisticWrite;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.http.HttpResponse;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Where sessions compute their writes beside each other ({@code concurrency.parallelWrites}), the load of a
 * streamed batch is such a write: it converts its rows sharing the engine and takes the data only to apply them, as
 * an INSERT ... SELECT a client sends does. Each case has another session act from inside a function the pipe's
 * projection calls, while the batch's statement is under way: a statement that held the engine alone would keep the
 * other session waiting for good, and the case would end by its bounded wait.
 */
@Timeout(value = 600, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class StreamingComputedBesideTest extends StreamingEndpointTestBase {

    private static final AtomicInteger CALLS = new AtomicInteger();
    private static final AtomicReference<Runnable> MEANWHILE = new AtomicReference<Runnable>();
    private static final AtomicReference<Throwable> FAILED = new AtomicReference<Throwable>();

    /** What the pipe's projection calls for each row: on the first call another session acts, to its end. */
    public static int poke(final int value) {
        final Runnable other = MEANWHILE.get();
        if (CALLS.getAndIncrement() == 0 && other != null) {
            final Thread acting = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        other.run();
                    } catch (final Throwable failed) {
                        FAILED.compareAndSet(null, failed);
                    }
                }
            }, "meanwhile");
            acting.start();
            try {
                BoundedWait.join(acting);
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        return value;
    }

    @Override
    protected EngineConfig config() {
        final EngineConfig config = super.config();
        config.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, "true");
        return config;
    }

    @BeforeEach
    public void createObjects() {
        CALLS.set(0);
        MEANWHILE.set(null);
        FAILED.set(null);
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.T (ID NUMBER, V NUMBER)",
            "CREATE OR REPLACE TABLE SDB.PUBLIC.SIDE (K NUMBER)",
            "INSERT INTO SDB.PUBLIC.SIDE VALUES (1)",
            "USE SCHEMA SDB.PUBLIC",
            "CREATE OR REPLACE FUNCTION SDB.PUBLIC.POKE(X INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'P.f'"
                + " AS $$ class P { public static int f(int x) {"
                + " return dev.frostlake.http.streaming.StreamingComputedBesideTest.poke(x); } } $$",
            """
            CREATE OR REPLACE PIPE SDB.PUBLIC.POKING AS COPY INTO T (ID, V)
              FROM (SELECT $1:id::NUMBER, POKE($1:v::INT) FROM TABLE(DATA_SOURCE(TYPE => 'STREAMING')))""",
            """
            CREATE OR REPLACE PIPE SDB.PUBLIC.READING AS COPY INTO T (ID, V)
              FROM (SELECT $1:id::NUMBER, POKE($1:v::INT) + (SELECT MAX(K) FROM SDB.PUBLIC.SIDE)
                      FROM TABLE(DATA_SOURCE(TYPE => 'STREAMING')))""");
    }

    private long asks() {
        return server.getEngine().engineAsks();
    }

    @Test
    public void aBatchTakesTheDataOnlyToApplyItsRows() throws Exception {
        final String token = open("T-STREAMING", "C");
        final long settled = OptimisticWrite.settledCount();
        final long before = asks();

        append("T-STREAMING", "C", token, "2", "{\"id\":1,\"v\":10}", "{\"id\":2,\"v\":20}");

        assertEquals(1L, OptimisticWrite.settledCount() - settled, "the load computed beside the others");
        assertEquals(1L, asks() - before);
        assertEquals(Arrays.asList("1|10", "2|20"), rows("SELECT ID, V FROM SDB.PUBLIC.T ORDER BY ID"));
    }

    @Test
    public void anotherSessionWritesTheTableWhileABatchIsConverted() throws Exception {
        final String token = open("POKING", "C");
        MEANWHILE.set(new Runnable() {
            @Override
            public void run() {
                sql("INSERT INTO SDB.PUBLIC.T VALUES (100, 100)", "UPDATE SDB.PUBLIC.T SET V = V + 1");
            }
        });
        CALLS.set(0);
        final long settled = OptimisticWrite.settledCount();
        final long reran = OptimisticWrite.staleCount();

        append("POKING", "C", token, "3", "{\"id\":1,\"v\":10}", "{\"id\":2,\"v\":20}", "{\"id\":3,\"v\":30}");

        assertNull(FAILED.get());
        assertEquals(3, CALLS.get(), "the rows were converted once: the load reads no table");
        // The other session's two statements, and the load.
        assertEquals(3L, OptimisticWrite.settledCount() - settled);
        assertEquals(0L, OptimisticWrite.staleCount() - reran);
        assertEquals(Arrays.asList("1|10", "2|20", "3|30", "100|101"),
            rows("SELECT ID, V FROM SDB.PUBLIC.T ORDER BY ID"));
        assertEquals(3L, status("POKING", "C").path("rows_inserted").asLong());
    }

    @Test
    public void anotherSessionReadsTheTableWhileABatchIsConverted() throws Exception {
        final String token = append("POKING", "C", open("POKING", "C"), "1", "{\"id\":1,\"v\":10}");
        final AtomicReference<String> read = new AtomicReference<String>();
        MEANWHILE.set(new Runnable() {
            @Override
            public void run() {
                read.set(rows("SELECT COUNT(*), SUM(V) FROM SDB.PUBLIC.T").toString());
            }
        });
        CALLS.set(0);

        append("POKING", "C", token, "3", "{\"id\":2,\"v\":20}", "{\"id\":3,\"v\":30}");

        assertNull(FAILED.get());
        assertEquals("[1|10]", read.get(), "the query read the table as it was before the batch applied");
        assertEquals(Arrays.asList("3|60"), rows("SELECT COUNT(*), SUM(V) FROM SDB.PUBLIC.T"));
    }

    @Test
    public void aBatchOfAnotherChannelLoadsWhileABatchIsConverted() throws Exception {
        final String token = open("POKING", "C");
        final String other = open("T-STREAMING", "D");
        MEANWHILE.set(new Runnable() {
            @Override
            public void run() {
                try {
                    append("T-STREAMING", "D", other, "1", "{\"id\":50,\"v\":5}", "{\"id\":51,\"v\":6}");
                } catch (final Exception failed) {
                    throw new IllegalStateException(failed);
                }
            }
        });
        CALLS.set(0);

        append("POKING", "C", token, "2", "{\"id\":1,\"v\":10}", "{\"id\":2,\"v\":20}");

        assertNull(FAILED.get());
        assertEquals(Arrays.asList("1|10", "2|20", "50|5", "51|6"),
            rows("SELECT ID, V FROM SDB.PUBLIC.T ORDER BY ID"));
        assertEquals(2L, status("POKING", "C").path("rows_inserted").asLong());
        assertEquals(2L, status("T-STREAMING", "D").path("rows_inserted").asLong());
    }

    @Test
    public void aBatchWhoseProjectionReadATableWrittenMeanwhileIsConvertedAgainAndLoadedOnce() throws Exception {
        final String token = open("READING", "C");
        MEANWHILE.set(new Runnable() {
            @Override
            public void run() {
                sql("INSERT INTO SDB.PUBLIC.SIDE VALUES (1000)");
            }
        });
        CALLS.set(0);
        final long reran = OptimisticWrite.staleCount();
        final long before = asks();

        final HttpResponse<String> appended = send("POST", DATA + "READING/channels/C/rows?continuationToken=" + token
            + "&offsetToken=2", NDJSON, "{\"id\":1,\"v\":10}\n{\"id\":2,\"v\":20}\n");

        assertEquals(200, appended.statusCode(), appended.body());
        assertNull(FAILED.get());
        assertEquals(1L, OptimisticWrite.staleCount() - reran, "the table the projection read was written meanwhile");
        assertEquals(4, CALLS.get(), "the two rows were converted, and converted again");
        // The batch's one wait, and the other session's statement.
        assertEquals(2L, asks() - before);
        assertEquals(Arrays.asList("1|1010", "2|1020"), rows("SELECT ID, V FROM SDB.PUBLIC.T ORDER BY ID"));
        assertEquals(2L, status("READING", "C").path("rows_inserted").asLong());
        assertEquals("2", status("READING", "C").path("last_committed_offset_token").asString());
    }
}
