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
package dev.frostlake.transaction;

import dev.frostlake.BoundedWait;
import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A TRUNCATE computes beside other sessions' statements as a DELETE of every row does
 * ({@code concurrency.parallelWrites}): on its own, in a procedure and in a transaction, which a ROLLBACK undoes.
 */
public class TruncateBesideTest {

    private static final Logger LOG = LoggerFactory.getLogger(TruncateBesideTest.class);

    private ConcurrentDatabaseEngine engine;
    private SessionContext session;

    @BeforeEach
    public void setUp() {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, "true");
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        session = engine.createSession();
        engine.execute("CREATE DATABASE d", session);
        engine.execute("USE d.PUBLIC", session);
        engine.execute("CREATE TABLE q (k INT)", session);
        engine.execute("INSERT INTO q VALUES (1), (2), (3)", session);
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private long number(final SessionContext in, final String sql) {
        return ((Number) engine.executeQuery(sql, in).getRows().get(0).getValues().get(0)).longValue();
    }

    @Test
    public void aTruncateSentOnItsOwnComputesBeside() {
        final long settled = OptimisticWrite.settledCount();

        engine.execute("TRUNCATE TABLE q", session);

        assertEquals(settled + 1, OptimisticWrite.settledCount(), "the statement took the data only to apply");
        assertEquals(0L, number(session, "SELECT COUNT(*) FROM q"));
    }

    @Test
    public void aTruncateOfATemporaryTableInAProcedureComputesBeside() {
        engine.execute("CREATE TEMPORARY TABLE mine (k INT)", session);
        engine.execute("INSERT INTO mine VALUES (1), (2)", session);
        engine.execute("CREATE PROCEDURE wipe() RETURNS INT LANGUAGE SQL AS "
            + "'BEGIN TRUNCATE TABLE mine; RETURN (SELECT COUNT(*) FROM mine); END'", session);
        final long settled = OptimisticWrite.settledCount();

        assertEquals(0L, number(session, "CALL wipe()"));

        assertEquals(settled + 1, OptimisticWrite.settledCount(), "the statement took the data only to apply");
    }

    @Test
    public void aTruncateInATransactionIsUndoneByItsRollback() {
        final SessionContext other = engine.createSession();
        engine.execute("USE d.PUBLIC", other);

        engine.execute("BEGIN", session);
        engine.execute("TRUNCATE TABLE q", session);
        assertEquals(0L, number(session, "SELECT COUNT(*) FROM q"), "the transaction reads the table empty");
        assertEquals(3L, number(other, "SELECT COUNT(*) FROM q"), "another session reads the committed rows");
        engine.execute("ROLLBACK", session);
        assertEquals(3L, number(session, "SELECT COUNT(*) FROM q"), "the rows are back");

        engine.execute("BEGIN", session);
        engine.execute("TRUNCATE TABLE q", session);
        engine.execute("COMMIT", session);
        assertEquals(0L, number(other, "SELECT COUNT(*) FROM q"), "the commit empties the table for everyone");
    }

    @Test
    public void aTruncateOfAMissingTableIsRefusedAndForgivenWithIfExists() {
        engine.execute("TRUNCATE TABLE IF EXISTS nothing_here", session);
        RuntimeException refused = null;
        try {
            engine.execute("TRUNCATE TABLE nothing_here", session);
        } catch (final RuntimeException expected) {
            refused = expected;
        }
        assertEquals(true, refused != null, "a missing table is refused");
        assertEquals(3L, number(session, "SELECT COUNT(*) FROM q"));
    }

    @Test
    public void truncatesBesideInsertsLeaveWholeStatements() throws InterruptedException {
        final int sessions = 8;
        final int rounds = 40;
        final AtomicInteger torn = new AtomicInteger();
        final AtomicInteger failures = new AtomicInteger();
        engine.execute("TRUNCATE TABLE q", session);
        final List<Thread> threads = new ArrayList<Thread>();
        for (int t = 0; t < sessions; t++) {
            final int id = t;
            final Thread thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    final SessionContext own = engine.createSession();
                    engine.execute("USE d.PUBLIC", own);
                    engine.execute("CREATE TEMPORARY TABLE mine (k INT)", own);
                    for (int i = 0; i < rounds; i++) {
                        try {
                            if (id % 4 == 0) {
                                engine.execute(
                                    "INSERT INTO q SELECT SEQ4() FROM TABLE(GENERATOR(ROWCOUNT => 10))", own);
                            } else if (id % 4 == 1) {
                                engine.execute("TRUNCATE TABLE q", own);
                            } else if (id % 4 == 2) {
                                if (number(own, "SELECT COUNT(*) FROM q") % 10 != 0) {
                                    torn.incrementAndGet();
                                }
                            } else {
                                engine.execute(
                                    "INSERT INTO mine SELECT SEQ4() FROM TABLE(GENERATOR(ROWCOUNT => 7))", own);
                                final long filled = number(own, "SELECT COUNT(*) FROM mine");
                                engine.execute("TRUNCATE TABLE mine", own);
                                if (filled != 7L || number(own, "SELECT COUNT(*) FROM mine") != 0L) {
                                    torn.incrementAndGet();
                                }
                            }
                        } catch (final RuntimeException failed) {
                            LOG.warn("statement failed", failed);
                            failures.incrementAndGet();
                        }
                    }
                }
            });
            threads.add(thread);
            thread.start();
        }
        for (final Thread thread : threads) {
            BoundedWait.join(thread);
        }
        assertEquals(0, failures.get(), "no statement failed");
        assertEquals(0, torn.get(), "every read saw whole statements");
        assertEquals(0L, number(session, "SELECT COUNT(*) FROM q") % 10, "the table holds whole inserts");
    }
}
