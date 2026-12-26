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
package dev.frostlake.stream;

import dev.frostlake.BoundedWait;
import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.metastore.model.Stream;
import dev.frostlake.metastore.model.StreamRecord;
import dev.frostlake.metastore.model.StreamVersion;
import dev.frostlake.storage.RowsLocked;
import dev.frostlake.transaction.Transaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A stream on a view that reads tables of two databases takes the changes of commits to either table in the order
 * the commits were numbered, also where sessions' statements are computed beside each other and each commit holds
 * only what it changes: a commit holds the stream beside its table's rows and draws its number holding both, so the
 * stream's records and versions stand in that order, which a read that ends at a transaction's start counts on.
 *
 * <p>Engine internals - the stream's records and what a commit holds - are asked, so the class is embedded-only.
 */
public class ViewStreamOverTwoDatabasesCommitOrderTest {

    private static final int COMMITS = 150;

    private ConcurrentDatabaseEngine engine;
    private SessionContext one;
    private SessionContext two;

    private void start(final boolean parallelWrites) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        one = engine.createSession();
        two = engine.createSession();
        engine.execute("CREATE DATABASE one_db", one);
        engine.execute("CREATE DATABASE two_db", one);
        engine.execute("CREATE DATABASE home_db", one);
        engine.execute("CREATE TABLE one_db.public.t (id INT)", one);
        engine.execute("CREATE TABLE two_db.public.t (id INT)", one);
        engine.execute("CREATE VIEW home_db.public.v AS SELECT id FROM one_db.public.t"
            + " UNION ALL SELECT id FROM two_db.public.t", one);
        engine.execute("CREATE STREAM home_db.public.s ON VIEW home_db.public.v", one);
        engine.execute("USE one_db.public", one);
        engine.execute("USE two_db.public", two);
    }

    @AfterEach
    public void tearDown() {
        if (engine != null) {
            engine.shutdown();
        }
    }

    private Stream stream() {
        return engine.getEngine().getCatalog().getDatabase("HOME_DB").getSchema("PUBLIC").getStream("S");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aCommitToEitherTableHoldsTheStream(final boolean parallelWrites) {
        start(parallelWrites);
        for (final SessionContext session : new SessionContext[] {one, two}) {
            engine.execute("BEGIN", session);
            engine.execute("INSERT INTO t VALUES (1)", session);
            final Transaction open = engine.getEngine().getTransactionManager().getActiveTransactions()
                .iterator().next();
            final Set<RowsLocked> held = engine.getEngine().getTransactionManager().rowsToHold(open).written();
            assertTrue(held != null && held.contains(stream()), "the commit holds the stream beside its table");
            engine.execute("COMMIT", session);
        }
        assertEquals(2, stream().getUnconsumedRecords().size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void commitsBesideEachOtherLeaveTheStreamInCommitOrder(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        final CountDownLatch together = new CountDownLatch(1);
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final Thread first = writer("writes-one", one, together, failure, false);
        final Thread second = writer("writes-two", two, together, failure, true);
        first.start();
        second.start();
        together.countDown();
        BoundedWait.join(first);
        BoundedWait.join(second);
        assertNull(failure.get());
        final List<StreamRecord> records = stream().getUnconsumedRecords();
        assertEquals(2 * COMMITS, records.size());
        long last = Long.MIN_VALUE;
        for (final StreamRecord record : records) {
            assertTrue(record.getSequence() >= last, "a record stands before one an earlier commit wrote");
            last = record.getSequence();
        }
        final List<StreamVersion> versions = stream().getPendingVersions();
        assertEquals(2 * COMMITS, versions.size());
        last = Long.MIN_VALUE;
        for (final StreamVersion version : versions) {
            assertTrue(version.getSequence() > last, "a version stands before one an earlier commit wrote");
            last = version.getSequence();
        }
    }

    private Thread writer(final String name, final SessionContext session, final CountDownLatch together,
                          final AtomicReference<Throwable> failure, final boolean inTransactions) {
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    BoundedWait.await(together);
                    for (int i = 0; i < COMMITS; i++) {
                        if (inTransactions) {
                            engine.execute("BEGIN", session);
                        }
                        engine.execute("INSERT INTO t VALUES (" + i + ")", session);
                        if (inTransactions) {
                            engine.execute("COMMIT", session);
                        }
                    }
                } catch (final Throwable failed) {
                    failure.compareAndSet(null, failed);
                }
            }
        }, name);
        thread.setDaemon(true);
        return thread;
    }
}
