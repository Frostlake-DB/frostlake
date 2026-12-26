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
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Sessions of one engine computing their DML statements beside each other ({@code concurrency.parallelWrites}), sent
 * on their own, run by procedures or inside transactions: what the tables hold in the end is what the statements run one at a time leave,
 * no update is lost where sessions write one table, and a reader never sees half a statement.
 */
public class ParallelWritesTest {

    private static final int SESSIONS = 6;

    private ConcurrentDatabaseEngine engine;

    @BeforeEach
    public void setUp() {
        engine = engine(true);
    }

    @AfterEach
    public void tearDown() {
        if (engine != null) {
            engine.shutdown();
        }
    }

    private static ConcurrentDatabaseEngine engine(final boolean parallel) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallel));
        return new ConcurrentDatabaseEngine(new EngineConfig(properties));
    }

    private static long number(final ConcurrentDatabaseEngine on, final SessionContext session, final String sql) {
        return ((Number) on.executeQuery(sql, session).getRows().get(0).getValues().get(0)).longValue();
    }

    private static void runAll(final List<Thread> threads) throws InterruptedException {
        for (final Thread thread : threads) {
            thread.start();
        }
        for (final Thread thread : threads) {
            BoundedWait.join(thread);
        }
    }

    /** One session's deterministic work on its own database. */
    private static void ownTableWork(final ConcurrentDatabaseEngine on, final int id) {
        final SessionContext session = on.createSession();
        on.execute("CREATE DATABASE own" + id, session);
        on.execute("USE own" + id + ".PUBLIC", session);
        on.execute("CREATE TABLE t (k INT, v INT)", session);
        on.execute("INSERT INTO t SELECT SEQ4(), SEQ4() % 17 FROM TABLE(GENERATOR(ROWCOUNT => 400))", session);
        for (int i = 0; i < 25; i++) {
            on.execute("UPDATE t SET v = v + " + (id + 1) + " WHERE k % 3 = " + (i % 3), session);
            on.execute("INSERT INTO t SELECT k + 1000, v FROM t WHERE k < 20 AND v % 2 = " + (i % 2), session);
            on.execute("DELETE FROM t WHERE k >= 1000 AND v % 5 = " + (i % 5), session);
            on.execute("MERGE INTO t USING (SELECT " + i + " AS k) s ON t.k = s.k "
                + "WHEN MATCHED THEN UPDATE SET v = v * 2 WHEN NOT MATCHED THEN INSERT (k, v) VALUES (s.k, 0)", session);
        }
    }

    private static List<String> rowsOf(final ConcurrentDatabaseEngine on, final int id) {
        final ResultSet rows = on.executeQuery("SELECT k, v FROM own" + id + ".PUBLIC.t ORDER BY k, v",
            on.createSession());
        final List<String> texts = new ArrayList<String>();
        for (final Row row : rows.getRows()) {
            texts.add(String.valueOf(row.getValues()));
        }
        return texts;
    }

    @Test
    public void sessionsOnTheirOwnTablesLeaveWhatSerialRunsLeave() throws InterruptedException {
        final List<Thread> threads = new ArrayList<Thread>();
        for (int i = 0; i < SESSIONS; i++) {
            final int id = i;
            threads.add(new Thread(new Runnable() {
                @Override
                public void run() {
                    ownTableWork(engine, id);
                }
            }));
        }
        runAll(threads);
        final ConcurrentDatabaseEngine serial = engine(false);
        try {
            for (int i = 0; i < SESSIONS; i++) {
                ownTableWork(serial, i);
                assertEquals(rowsOf(serial, i), rowsOf(engine, i), "session " + i);
            }
        } finally {
            serial.shutdown();
        }
    }

    @Test
    public void sessionsWritingOneTableLoseNoUpdate() throws InterruptedException {
        final SessionContext setup = engine.createSession();
        engine.execute("CREATE DATABASE d", setup);
        engine.execute("USE d.PUBLIC", setup);
        engine.execute("CREATE TABLE acct (id INT, bal INT)", setup);
        engine.execute("INSERT INTO acct SELECT SEQ4(), 1000 FROM TABLE(GENERATOR(ROWCOUNT => 20))", setup);
        engine.execute("CREATE TABLE cnt (id INT, n INT)", setup);
        engine.execute("INSERT INTO cnt SELECT SEQ4(), 0 FROM TABLE(GENERATOR(ROWCOUNT => 3))", setup);
        engine.execute("CREATE TABLE log (total INT)", setup);
        final AtomicLong increments = new AtomicLong();
        final AtomicInteger brokenSums = new AtomicInteger();
        final List<String> failures = new ArrayList<String>();
        final List<Thread> threads = new ArrayList<Thread>();
        for (int i = 0; i < SESSIONS; i++) {
            final int id = i;
            threads.add(new Thread(new Runnable() {
                @Override
                public void run() {
                    final SessionContext session = engine.createSession();
                    engine.execute("USE d.PUBLIC", session);
                    final Random random = new Random(id);
                    for (int round = 0; round < 120; round++) {
                        try {
                            final int kind = random.nextInt(5);
                            if (kind == 0) {
                                // Moves 7 from one account to another in one statement: the sum never changes.
                                final int from = random.nextInt(20);
                                final int to = (from + 1 + random.nextInt(19)) % 20;
                                engine.execute("UPDATE acct SET bal = bal + CASE id WHEN " + from
                                    + " THEN -7 ELSE 7 END WHERE id IN (" + from + ", " + to + ")", session);
                            } else if (kind == 1) {
                                engine.execute("UPDATE cnt SET n = n + 1 WHERE id = " + random.nextInt(3), session);
                                increments.incrementAndGet();
                            } else if (kind == 2) {
                                engine.execute("INSERT INTO log SELECT SUM(bal) FROM acct", session);
                            } else if (kind == 3) {
                                if (number(engine, session, "SELECT SUM(bal) FROM acct") != 20000L) {
                                    brokenSums.incrementAndGet();
                                }
                            } else {
                                engine.execute("MERGE INTO cnt USING (SELECT " + random.nextInt(3) + " AS id) s "
                                    + "ON cnt.id = s.id WHEN MATCHED THEN UPDATE SET n = n + 1", session);
                                increments.incrementAndGet();
                            }
                        } catch (final RuntimeException failed) {
                            synchronized (failures) {
                                failures.add(String.valueOf(failed.getMessage()));
                            }
                        }
                    }
                }
            }));
        }
        runAll(threads);
        assertEquals(new ArrayList<String>(), failures);
        assertEquals(0, brokenSums.get(), "a reader saw half a statement");
        assertEquals(20000L, number(engine, setup, "SELECT SUM(bal) FROM acct"));
        assertEquals(increments.get(), number(engine, setup, "SELECT SUM(n) FROM cnt"), "an increment was lost");
        assertEquals(0L, number(engine, setup, "SELECT COUNT(*) FROM log WHERE total <> 20000"),
            "a statement computed from half of another");
    }

    /** One session's deterministic work on its own database, through a procedure that also runs DDL. */
    private static void ownProcedureWork(final ConcurrentDatabaseEngine on, final int id) {
        final SessionContext session = on.createSession();
        on.execute("CREATE DATABASE own" + id, session);
        on.execute("USE own" + id + ".PUBLIC", session);
        on.execute("CREATE TABLE t (k INT, v INT)", session);
        on.execute("INSERT INTO t SELECT SEQ4(), SEQ4() % 17 FROM TABLE(GENERATOR(ROWCOUNT => 300))", session);
        on.execute("""
            CREATE PROCEDURE step(n INT) RETURNS INT LANGUAGE SQL AS '
            DECLARE c INT;
            BEGIN
              UPDATE t SET v = v + 1 WHERE k % 7 = :n % 7;
              CREATE OR REPLACE TEMPORARY TABLE picked AS SELECT k, v FROM t WHERE v % 3 = :n % 3;
              INSERT INTO t SELECT k + 1000, v FROM picked WHERE k < 30;
              SELECT COUNT(*) INTO :c FROM t;
              IF (c > 400) THEN
                DELETE FROM t WHERE k >= 1000 AND v % 2 = 0;
              END IF;
              FOR i IN 1 TO 2 DO
                EXECUTE IMMEDIATE ''UPDATE t SET v = v + 2 WHERE k = '' || :n;
              END FOR;
              RETURN c;
            END'
            """, session);
        for (int i = 0; i < 20; i++) {
            on.execute("CALL step(" + i + ")", session);
        }
    }

    @Test
    public void proceduresOnTheirOwnTablesLeaveWhatSerialRunsLeave() throws InterruptedException {
        final List<Thread> threads = new ArrayList<Thread>();
        for (int i = 0; i < SESSIONS; i++) {
            final int id = i;
            threads.add(new Thread(new Runnable() {
                @Override
                public void run() {
                    ownProcedureWork(engine, id);
                }
            }));
        }
        runAll(threads);
        final ConcurrentDatabaseEngine serial = engine(false);
        try {
            for (int i = 0; i < SESSIONS; i++) {
                ownProcedureWork(serial, i);
                assertEquals(rowsOf(serial, i), rowsOf(engine, i), "session " + i);
            }
        } finally {
            serial.shutdown();
        }
    }

    @Test
    public void proceduresWritingOneTableLoseNoUpdate() throws InterruptedException {
        final SessionContext setup = engine.createSession();
        engine.execute("CREATE DATABASE d", setup);
        engine.execute("USE d.PUBLIC", setup);
        engine.execute("CREATE TABLE acct (id INT, bal INT)", setup);
        engine.execute("INSERT INTO acct SELECT SEQ4(), 1000 FROM TABLE(GENERATOR(ROWCOUNT => 20))", setup);
        engine.execute("CREATE TABLE cnt (id INT, n INT)", setup);
        engine.execute("INSERT INTO cnt SELECT SEQ4(), 0 FROM TABLE(GENERATOR(ROWCOUNT => 3))", setup);
        engine.execute("CREATE TABLE log (total INT)", setup);
        engine.execute("CREATE PROCEDURE bump(k INT) RETURNS INT LANGUAGE SQL AS "
            + "'BEGIN UPDATE cnt SET n = n + 1 WHERE id = :k; RETURN 1; END'", setup);
        // Four increments, a transfer that keeps the sum, a log row of the sum it reads, and now and then DDL.
        engine.execute("""
            CREATE PROCEDURE work(x INT, y INT, k INT) RETURNS INT LANGUAGE SQL AS '
            DECLARE total INT;
            BEGIN
              UPDATE acct SET bal = bal + CASE id WHEN :x THEN -7 ELSE 7 END WHERE id IN (:x, :y);
              CALL bump(:k);
              EXECUTE IMMEDIATE ''UPDATE cnt SET n = n + 1 WHERE id = '' || :k;
              SELECT SUM(bal) INTO :total FROM acct;
              INSERT INTO log VALUES (:total);
              IF (k = 0) THEN
                CREATE OR REPLACE TEMPORARY TABLE scratch AS SELECT id, bal FROM acct WHERE id < 5;
              END IF;
              FOR i IN 1 TO 2 DO
                UPDATE cnt SET n = n + 1 WHERE id = :k;
              END FOR;
              RETURN total;
            END'
            """, setup);
        final AtomicLong increments = new AtomicLong();
        final AtomicInteger brokenSums = new AtomicInteger();
        final List<String> failures = new ArrayList<String>();
        final List<Thread> threads = new ArrayList<Thread>();
        for (int i = 0; i < SESSIONS; i++) {
            final int id = i;
            threads.add(new Thread(new Runnable() {
                @Override
                public void run() {
                    final SessionContext session = engine.createSession();
                    engine.execute("USE d.PUBLIC", session);
                    final Random random = new Random(id);
                    for (int round = 0; round < 60; round++) {
                        try {
                            final int kind = random.nextInt(4);
                            if (kind < 2) {
                                final int from = random.nextInt(20);
                                final int to = (from + 1 + random.nextInt(19)) % 20;
                                if (number(engine, session, "CALL work(" + from + ", " + to + ", "
                                        + random.nextInt(3) + ")") != 20000L) {
                                    brokenSums.incrementAndGet();
                                }
                                increments.addAndGet(4);
                            } else if (kind == 2) {
                                if (number(engine, session, "SELECT SUM(bal) FROM acct") != 20000L) {
                                    brokenSums.incrementAndGet();
                                }
                            } else {
                                engine.execute("UPDATE cnt SET n = n + 1 WHERE id = " + random.nextInt(3), session);
                                increments.incrementAndGet();
                            }
                        } catch (final RuntimeException failed) {
                            synchronized (failures) {
                                failures.add(String.valueOf(failed.getMessage()));
                            }
                        }
                    }
                }
            }));
        }
        runAll(threads);
        assertEquals(new ArrayList<String>(), failures);
        assertEquals(0, brokenSums.get(), "a statement saw half of another");
        assertEquals(20000L, number(engine, setup, "SELECT SUM(bal) FROM acct"));
        assertEquals(increments.get(), number(engine, setup, "SELECT SUM(n) FROM cnt"), "an increment was lost");
        assertEquals(0L, number(engine, setup, "SELECT COUNT(*) FROM log WHERE total <> 20000"));
    }

    @Test
    public void aTableCreatedFromAQueryHoldsOneStateOfItsSource() throws InterruptedException {
        final SessionContext setup = engine.createSession();
        engine.execute("CREATE DATABASE d", setup);
        engine.execute("USE d.PUBLIC", setup);
        engine.execute("CREATE TABLE acct (id INT, bal INT)", setup);
        engine.execute("INSERT INTO acct SELECT SEQ4(), 1000 FROM TABLE(GENERATOR(ROWCOUNT => 20))", setup);
        final AtomicInteger brokenSums = new AtomicInteger();
        final List<String> failures = new ArrayList<String>();
        final List<Thread> threads = new ArrayList<Thread>();
        for (int i = 0; i < SESSIONS; i++) {
            final int id = i;
            threads.add(new Thread(new Runnable() {
                @Override
                public void run() {
                    final SessionContext session = engine.createSession();
                    engine.execute("USE d.PUBLIC", session);
                    final Random random = new Random(id);
                    for (int round = 0; round < 60; round++) {
                        try {
                            if (id % 2 == 0) {
                                final int from = random.nextInt(20);
                                final int to = (from + 1 + random.nextInt(19)) % 20;
                                engine.execute("UPDATE acct SET bal = bal + CASE id WHEN " + from
                                    + " THEN -7 ELSE 7 END WHERE id IN (" + from + ", " + to + ")", session);
                            } else {
                                // A permanent table of the session's own name, then a temporary one.
                                final String kind = round % 2 == 0 ? "TABLE snap" + id : "TEMPORARY TABLE mine";
                                final String name = round % 2 == 0 ? "snap" + id : "mine";
                                engine.execute("CREATE OR REPLACE " + kind + " AS SELECT id, bal FROM acct", session);
                                if (number(engine, session, "SELECT SUM(bal) FROM " + name) != 20000L
                                        || number(engine, session, "SELECT COUNT(*) FROM " + name) != 20L) {
                                    brokenSums.incrementAndGet();
                                }
                            }
                        } catch (final RuntimeException failed) {
                            synchronized (failures) {
                                failures.add(String.valueOf(failed.getMessage()));
                            }
                        }
                    }
                }
            }));
        }
        runAll(threads);
        assertEquals(new ArrayList<String>(), failures);
        assertEquals(0, brokenSums.get(), "a table was created from half a statement");
        assertEquals(20000L, number(engine, setup, "SELECT SUM(bal) FROM acct"));
    }

    @Test
    public void aQueryBesideWideAppliesReadsWholeStatements() throws InterruptedException {
        final SessionContext setup = engine.createSession();
        engine.execute("CREATE DATABASE d", setup);
        engine.execute("CREATE TABLE d.PUBLIC.w (id INT, bal INT)", setup);
        engine.execute("INSERT INTO d.PUBLIC.w SELECT SEQ4(), 100 FROM TABLE(GENERATOR(ROWCOUNT => 4000))", setup);
        // The same two sums, read by a procedure's query.
        engine.execute("""
            CREATE PROCEDURE d.PUBLIC.sums() RETURNS TABLE (a INT, b INT) LANGUAGE SQL AS '
            DECLARE r RESULTSET DEFAULT (SELECT SUM(bal) a, (SELECT SUM(bal) FROM d.PUBLIC.w) b FROM d.PUBLIC.w);
            BEGIN
              RETURN TABLE(r);
            END'
            """, setup);
        final AtomicInteger writersLeft = new AtomicInteger(2);
        final AtomicInteger brokenSums = new AtomicInteger();
        final AtomicInteger unequalReads = new AtomicInteger();
        final List<String> failures = new ArrayList<String>();
        final List<Thread> threads = new ArrayList<Thread>();
        for (int i = 0; i < 2; i++) {
            threads.add(new Thread(new Runnable() {
                @Override
                public void run() {
                    final SessionContext session = engine.createSession();
                    try {
                        for (int round = 0; round < 40; round++) {
                            // Every row changes and the sum does not: half the rows go up by one, half down.
                            engine.execute("UPDATE d.PUBLIC.w SET bal = bal + CASE WHEN (id + " + round
                                + ") % 2 = 0 THEN 1 ELSE -1 END", session);
                        }
                    } catch (final RuntimeException failed) {
                        synchronized (failures) {
                            failures.add(String.valueOf(failed.getMessage()));
                        }
                    } finally {
                        writersLeft.decrementAndGet();
                    }
                }
            }));
        }
        for (int i = 0; i < 4; i++) {
            final String read = i % 2 == 0 ? "SELECT SUM(bal), (SELECT SUM(bal) FROM d.PUBLIC.w) FROM d.PUBLIC.w"
                : "CALL d.PUBLIC.sums()";
            threads.add(new Thread(new Runnable() {
                @Override
                public void run() {
                    final SessionContext session = engine.createSession();
                    while (writersLeft.get() > 0) {
                        try {
                            final List<Object> sums = engine.executeQuery(read, session)
                                .getRows().get(0).getValues();
                            if (((Number) sums.get(0)).longValue() != 400000L) {
                                brokenSums.incrementAndGet();
                            }
                            if (!sums.get(0).equals(sums.get(1))) {
                                unequalReads.incrementAndGet();
                            }
                        } catch (final RuntimeException failed) {
                            synchronized (failures) {
                                failures.add(String.valueOf(failed.getMessage()));
                            }
                        }
                    }
                }
            }));
        }
        runAll(threads);
        assertEquals(new ArrayList<String>(), failures);
        assertEquals(0, brokenSums.get(), "a query read half a statement");
        assertEquals(0, unequalReads.get(), "a query read one table in two states");
        assertEquals(400000L, number(engine, setup, "SELECT SUM(bal) FROM d.PUBLIC.w"));
    }

    @Test
    public void sessionsDrawingFromOneSequenceAndIdentityGetEachValueOnce() throws InterruptedException {
        final SessionContext setup = engine.createSession();
        engine.execute("CREATE DATABASE d", setup);
        engine.execute("CREATE SEQUENCE d.PUBLIC.sq", setup);
        engine.execute("CREATE TABLE d.PUBLIC.ids (id INT IDENTITY, n INT DEFAULT d.PUBLIC.sq.NEXTVAL, who INT)",
            setup);
        final List<String> failures = new ArrayList<String>();
        final List<Thread> threads = new ArrayList<Thread>();
        for (int i = 0; i < SESSIONS; i++) {
            final int id = i;
            threads.add(new Thread(new Runnable() {
                @Override
                public void run() {
                    final SessionContext session = engine.createSession();
                    for (int round = 0; round < 50; round++) {
                        try {
                            engine.execute("INSERT INTO d.PUBLIC.ids (who) VALUES (" + id + ")", session);
                            engine.execute("INSERT INTO d.PUBLIC.ids (n, who) VALUES (d.PUBLIC.sq.NEXTVAL, " + id + ")",
                                session);
                        } catch (final RuntimeException failed) {
                            synchronized (failures) {
                                failures.add(String.valueOf(failed.getMessage()));
                            }
                        }
                    }
                }
            }));
        }
        runAll(threads);
        assertEquals(new ArrayList<String>(), failures);
        final long rows = SESSIONS * 100L;
        assertEquals(rows, number(engine, setup, "SELECT COUNT(*) FROM d.PUBLIC.ids"));
        assertEquals(rows, number(engine, setup, "SELECT COUNT(DISTINCT id) FROM d.PUBLIC.ids"), "an identity twice");
        assertEquals(rows, number(engine, setup, "SELECT COUNT(DISTINCT n) FROM d.PUBLIC.ids"), "a sequence value twice");
    }

    @Test
    public void transactionsOnSharedTablesCommitWholeOrNotAtAll() throws InterruptedException {
        final SessionContext setup = engine.createSession();
        engine.execute("CREATE DATABASE d", setup);
        engine.execute("USE d.PUBLIC", setup);
        engine.execute("CREATE TABLE acct (id INT, bal INT)", setup);
        engine.execute("INSERT INTO acct SELECT SEQ4(), 1000 FROM TABLE(GENERATOR(ROWCOUNT => 20))", setup);
        engine.execute("CREATE TABLE cnt (id INT, n INT)", setup);
        engine.execute("INSERT INTO cnt SELECT SEQ4(), 0 FROM TABLE(GENERATOR(ROWCOUNT => 3))", setup);
        engine.execute("CREATE TABLE log (total INT)", setup);
        final AtomicLong increments = new AtomicLong();
        final AtomicInteger brokenSums = new AtomicInteger();
        final List<String> failures = new ArrayList<String>();
        final List<Thread> threads = new ArrayList<Thread>();
        for (int i = 0; i < SESSIONS; i++) {
            final int id = i;
            threads.add(new Thread(new Runnable() {
                @Override
                public void run() {
                    final SessionContext session = engine.createSession();
                    engine.execute("USE d.PUBLIC", session);
                    // Half the sessions open their transactions with BEGIN, half run with AUTOCOMMIT off.
                    final boolean explicit = id % 2 == 0;
                    if (!explicit) {
                        engine.execute("ALTER SESSION SET AUTOCOMMIT = FALSE", session);
                    }
                    final Random random = new Random(id);
                    for (int round = 0; round < 40; round++) {
                        try {
                            final int kind = random.nextInt(5);
                            if (kind < 3) {
                                final int from = random.nextInt(20);
                                final int to = (from + 1 + random.nextInt(19)) % 20;
                                if (explicit) {
                                    engine.execute("BEGIN", session);
                                }
                                // Two statements move 7: the sum holds only where both commit, or neither.
                                engine.execute("UPDATE acct SET bal = bal - 7 WHERE id = " + from, session);
                                engine.execute("UPDATE acct SET bal = bal + 7 WHERE id = " + to, session);
                                engine.execute("UPDATE cnt SET n = n + 1 WHERE id = " + random.nextInt(3), session);
                                engine.execute("INSERT INTO log SELECT SUM(bal) FROM acct", session);
                                if (random.nextInt(5) == 0) {
                                    engine.execute("ROLLBACK", session);
                                } else {
                                    engine.execute("COMMIT", session);
                                    increments.incrementAndGet();
                                }
                            } else if (kind == 3) {
                                if (number(engine, session, "SELECT SUM(bal) FROM acct") != 20000L) {
                                    brokenSums.incrementAndGet();
                                }
                                engine.execute("COMMIT", session);
                            } else {
                                engine.execute("UPDATE cnt SET n = n + 1 WHERE id = " + random.nextInt(3), session);
                                engine.execute("COMMIT", session);
                                increments.incrementAndGet();
                            }
                        } catch (final RuntimeException failed) {
                            synchronized (failures) {
                                failures.add(String.valueOf(failed.getMessage()));
                            }
                        }
                    }
                }
            }));
        }
        runAll(threads);
        // A failure here would be a statement refused as a deadlock: two transactions each holding the table.
        assertEquals(new ArrayList<String>(), failures);
        assertEquals(0, brokenSums.get(), "a query read half a transaction");
        assertEquals(20000L, number(engine, setup, "SELECT SUM(bal) FROM acct"));
        assertEquals(increments.get(), number(engine, setup, "SELECT SUM(n) FROM cnt"), "an increment was lost");
        assertEquals(0L, number(engine, setup, "SELECT COUNT(*) FROM log WHERE total <> 20000"),
            "a statement read another transaction's half");
    }

    @Test
    public void proceduresThatOpenTransactionsCommitWholeOrNotAtAll() throws InterruptedException {
        final SessionContext setup = engine.createSession();
        engine.execute("CREATE DATABASE d", setup);
        engine.execute("USE d.PUBLIC", setup);
        engine.execute("CREATE TABLE acct (id INT, bal INT)", setup);
        engine.execute("INSERT INTO acct SELECT SEQ4(), 1000 FROM TABLE(GENERATOR(ROWCOUNT => 20))", setup);
        engine.execute("CREATE TABLE cnt (id INT, n INT)", setup);
        engine.execute("INSERT INTO cnt SELECT SEQ4(), 0 FROM TABLE(GENERATOR(ROWCOUNT => 3))", setup);
        engine.execute("CREATE TABLE log (total INT)", setup);
        // A transfer in two statements, a counter and a log row of the sum it reads, in one transaction the
        // procedure commits, or rolls back where k is 0.
        engine.execute("""
            CREATE PROCEDURE work(x INT, y INT, k INT) RETURNS INT LANGUAGE SQL AS '
            DECLARE total INT;
            BEGIN
              BEGIN TRANSACTION;
              UPDATE acct SET bal = bal - 7 WHERE id = :x;
              UPDATE acct SET bal = bal + 7 WHERE id = :y;
              UPDATE cnt SET n = n + 1 WHERE id = :k;
              SELECT SUM(bal) INTO :total FROM acct;
              INSERT INTO log VALUES (:total);
              IF (k = 0) THEN
                ROLLBACK;
                RETURN 20000;
              END IF;
              COMMIT;
              RETURN total;
            END'
            """, setup);
        final AtomicLong increments = new AtomicLong();
        final AtomicInteger brokenSums = new AtomicInteger();
        final List<String> failures = new ArrayList<String>();
        final List<Thread> threads = new ArrayList<Thread>();
        for (int i = 0; i < SESSIONS; i++) {
            final int id = i;
            threads.add(new Thread(new Runnable() {
                @Override
                public void run() {
                    final SessionContext session = engine.createSession();
                    engine.execute("USE d.PUBLIC", session);
                    final Random random = new Random(id);
                    for (int round = 0; round < 50; round++) {
                        try {
                            if (random.nextInt(3) < 2) {
                                final int from = random.nextInt(20);
                                final int to = (from + 1 + random.nextInt(19)) % 20;
                                final int k = random.nextInt(3);
                                if (number(engine, session, "CALL work(" + from + ", " + to + ", " + k + ")")
                                        != 20000L) {
                                    brokenSums.incrementAndGet();
                                }
                                if (k != 0) {
                                    increments.incrementAndGet();
                                }
                            } else if (number(engine, session, "SELECT SUM(bal) FROM acct") != 20000L) {
                                brokenSums.incrementAndGet();
                            }
                        } catch (final RuntimeException failed) {
                            synchronized (failures) {
                                failures.add(String.valueOf(failed.getMessage()));
                            }
                        }
                    }
                }
            }));
        }
        runAll(threads);
        assertEquals(new ArrayList<String>(), failures);
        assertEquals(0, brokenSums.get(), "a statement saw half a transaction");
        assertEquals(20000L, number(engine, setup, "SELECT SUM(bal) FROM acct"));
        assertEquals(increments.get(), number(engine, setup, "SELECT SUM(n) FROM cnt"),
            "a rolled back increment stayed, or a committed one was lost");
        assertEquals(0L, number(engine, setup, "SELECT COUNT(*) FROM log WHERE total <> 20000"));
    }

    /** One session loading its own table from its own stream, a transaction around each load. */
    private static void ownStreamWork(final ConcurrentDatabaseEngine on, final int id) {
        final SessionContext session = on.createSession();
        on.execute("CREATE DATABASE load" + id, session);
        on.execute("USE load" + id + ".PUBLIC", session);
        on.execute("CREATE TABLE src (k INT, v INT)", session);
        on.execute("CREATE STREAM changes ON TABLE src", session);
        on.execute("CREATE TABLE tgt (k INT, v INT)", session);
        for (int i = 0; i < 20; i++) {
            on.execute("INSERT INTO src SELECT SEQ4() + " + (i * 10) + ", " + (id + i)
                + " FROM TABLE(GENERATOR(ROWCOUNT => 10))", session);
            on.execute("UPDATE src SET v = v + 1 WHERE k % 4 = " + (i % 4), session);
            on.execute("BEGIN", session);
            on.execute("DELETE FROM tgt WHERE k IN (SELECT k FROM changes WHERE METADATA$ACTION = 'DELETE')",
                session);
            on.execute("COMMIT", session);
            on.execute("BEGIN", session);
            on.execute("INSERT INTO tgt SELECT k, v FROM changes WHERE METADATA$ACTION = 'INSERT'", session);
            on.execute("COMMIT", session);
        }
    }

    private static List<String> loadedRows(final ConcurrentDatabaseEngine on, final int id, final String table) {
        final ResultSet rows = on.executeQuery("SELECT k, v FROM load" + id + ".PUBLIC." + table + " ORDER BY k, v",
            on.createSession());
        final List<String> texts = new ArrayList<String>();
        for (final Row row : rows.getRows()) {
            texts.add(String.valueOf(row.getValues()));
        }
        return texts;
    }

    @Test
    public void loadersOfTheirOwnStreamsLeaveWhatSerialRunsLeave() throws InterruptedException {
        final List<Thread> threads = new ArrayList<Thread>();
        for (int i = 0; i < SESSIONS; i++) {
            final int id = i;
            threads.add(new Thread(new Runnable() {
                @Override
                public void run() {
                    ownStreamWork(engine, id);
                }
            }));
        }
        runAll(threads);
        final ConcurrentDatabaseEngine serial = engine(false);
        try {
            for (int i = 0; i < SESSIONS; i++) {
                ownStreamWork(serial, i);
                assertEquals(loadedRows(serial, i, "tgt"), loadedRows(engine, i, "tgt"), "session " + i);
                assertEquals(0L, number(engine, engine.createSession(),
                    "SELECT COUNT(*) FROM load" + i + ".PUBLIC.changes"), "a load left its stream unread");
            }
        } finally {
            serial.shutdown();
        }
    }

    @Test
    public void loadersOfOneStreamStoreEachChangeOnce() throws InterruptedException {
        final SessionContext setup = engine.createSession();
        engine.execute("CREATE DATABASE d", setup);
        engine.execute("USE d.PUBLIC", setup);
        engine.execute("CREATE TABLE src (k INT)", setup);
        engine.execute("CREATE STREAM changes ON TABLE src APPEND_ONLY = TRUE", setup);
        engine.execute("CREATE TABLE tgt (k INT)", setup);
        final AtomicLong stored = new AtomicLong();
        final List<String> failures = new ArrayList<String>();
        final List<Thread> threads = new ArrayList<Thread>();
        for (int i = 0; i < SESSIONS; i++) {
            final int id = i;
            threads.add(new Thread(new Runnable() {
                @Override
                public void run() {
                    final SessionContext session = engine.createSession();
                    engine.execute("USE d.PUBLIC", session);
                    for (int round = 0; round < 30; round++) {
                        try {
                            if (id % 3 == 0) {
                                // A writer of the stream's table.
                                engine.execute("INSERT INTO src SELECT SEQ4() + " + (id * 100000 + round * 100)
                                    + " FROM TABLE(GENERATOR(ROWCOUNT => 5))", session);
                                stored.addAndGet(5);
                            } else if (id % 3 == 1) {
                                // A loader whose transaction holds the stream from its read to its COMMIT.
                                engine.execute("BEGIN", session);
                                engine.execute("INSERT INTO tgt SELECT k FROM changes", session);
                                if (round % 7 == 3) {
                                    engine.execute("ROLLBACK", session);
                                } else {
                                    engine.execute("COMMIT", session);
                                }
                            } else {
                                // A loader that consumes the stream in one statement.
                                engine.execute("INSERT INTO tgt SELECT k FROM changes", session);
                            }
                        } catch (final RuntimeException failed) {
                            synchronized (failures) {
                                failures.add(String.valueOf(failed.getMessage()));
                            }
                        }
                    }
                }
            }));
        }
        runAll(threads);
        engine.execute("INSERT INTO tgt SELECT k FROM changes", setup);
        assertEquals(new ArrayList<String>(), failures);
        assertEquals(stored.get(), number(engine, setup, "SELECT COUNT(*) FROM tgt"),
            "a change was stored twice, or lost");
        assertEquals(stored.get(), number(engine, setup, "SELECT COUNT(DISTINCT k) FROM tgt"),
            "a change was stored twice");
    }

    @Test
    public void temporaryTablesCreatedBesideTransfersHoldWholeRows() throws InterruptedException {
        final SessionContext setup = engine.createSession();
        engine.execute("CREATE DATABASE d", setup);
        engine.execute("USE d.PUBLIC", setup);
        engine.execute("CREATE TABLE acct (id INT, bal INT)", setup);
        engine.execute("INSERT INTO acct SELECT SEQ4(), 1000 FROM TABLE(GENERATOR(ROWCOUNT => 40))", setup);
        engine.execute("CREATE TABLE seen (session INT, total INT)", setup);
        engine.execute("""
            CREATE PROCEDURE snap(s INT) RETURNS INT LANGUAGE SQL AS 'BEGIN
              CREATE OR REPLACE TEMPORARY TABLE mine AS SELECT id, bal FROM acct;
              INSERT INTO seen SELECT :s, SUM(bal) FROM mine;
              RETURN (SELECT SUM(bal) FROM mine); END'
            """, setup);
        final List<String> failures = new ArrayList<String>();
        final AtomicLong snapshots = new AtomicLong();
        final List<Thread> threads = new ArrayList<Thread>();
        for (int i = 0; i < SESSIONS; i++) {
            final int id = i;
            threads.add(new Thread(new Runnable() {
                @Override
                public void run() {
                    final SessionContext session = engine.createSession();
                    engine.execute("USE d.PUBLIC", session);
                    for (int round = 0; round < 30; round++) {
                        try {
                            if (id % 3 == 0) {
                                // Moves 7 from one account to the next: the sum stands.
                                engine.execute("UPDATE acct SET bal = bal + CASE id WHEN " + (round % 40)
                                    + " THEN -7 ELSE 7 END WHERE id IN (" + (round % 40) + ", "
                                    + ((round + 1) % 40) + ")", session);
                            } else if (id % 3 == 1) {
                                // Every session's table is named alike, and each reads its own.
                                engine.execute("CREATE OR REPLACE TEMPORARY TABLE mine AS SELECT id, bal FROM acct"
                                    + " WHERE id < " + (id + round), session);
                                final long rows = number(engine, session, "SELECT COUNT(*) FROM mine");
                                if (rows != Math.min(40, id + round)) {
                                    synchronized (failures) {
                                        failures.add("session " + id + " round " + round + " holds " + rows);
                                    }
                                }
                            } else {
                                final long total = number(engine, session, "CALL snap(" + id + ")");
                                snapshots.incrementAndGet();
                                if (total != 40000L) {
                                    synchronized (failures) {
                                        failures.add("a table created from half a transfer: " + total);
                                    }
                                }
                            }
                        } catch (final RuntimeException failed) {
                            synchronized (failures) {
                                failures.add(String.valueOf(failed.getMessage()));
                            }
                        }
                    }
                }
            }));
        }
        runAll(threads);
        assertEquals(new ArrayList<String>(), failures);
        assertEquals(40000L, number(engine, setup, "SELECT SUM(bal) FROM acct"));
        assertEquals(snapshots.get(), number(engine, setup, "SELECT COUNT(*) FROM seen WHERE total = 40000"));
        assertEquals(snapshots.get(), number(engine, setup, "SELECT COUNT(*) FROM seen"));
    }
}
