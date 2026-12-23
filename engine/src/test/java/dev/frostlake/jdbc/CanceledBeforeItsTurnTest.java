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

package dev.frostlake.jdbc;

import dev.frostlake.BoundedWait;
import dev.frostlake.DatabaseEngine;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A statement that is canceled while it waits for its turn - here behind another statement of its connection -
 * does not run once the turn comes: it ends with "SQL execution canceled" and writes nothing, also where it is a
 * statement with no check on its way, a short INSERT. The statement it waited for is not touched, and the canceled
 * one's object runs its next statement as usual.
 */
public class CanceledBeforeItsTurnTest {

    private static volatile CountDownLatch reached;
    private static volatile CountDownLatch release;

    private DatabaseEngine engine;

    /** What the held statement's function calls: it tells the test it runs, and waits to be let on. */
    public static int hold(final int value) throws InterruptedException {
        reached.countDown();
        if (!release.await(300, TimeUnit.SECONDS)) {
            throw new IllegalStateException("the held statement was never let on");
        }
        return value;
    }

    @BeforeEach
    public void setUp() {
        reached = new CountDownLatch(1);
        release = new CountDownLatch(1);
        engine = new DatabaseEngine();
        assertTrue(engine.execute("CREATE DATABASE d").isSuccess());
        assertTrue(engine.execute("USE SCHEMA d.PUBLIC").isSuccess());
        assertTrue(engine.execute("CREATE TABLE t (v INT)").isSuccess());
        assertTrue(engine.execute("""
            CREATE FUNCTION d.PUBLIC.hold(x INT) RETURNS INT LANGUAGE JAVA HANDLER = 'H.f' AS $$ class H {
            public static int f(int x) throws Exception {
                return dev.frostlake.jdbc.CanceledBeforeItsTurnTest.hold(x); } } $$""").isSuccess());
    }

    @AfterEach
    public void tearDown() {
        release.countDown();
        engine.shutdown();
    }

    /** Whether a statement's thread stands before its connection, which runs another of its statements. */
    private static boolean waitsForItsConnection(final Thread statement) {
        if (statement.getState() != Thread.State.BLOCKED) {
            return false;
        }
        final StackTraceElement[] frames = statement.getStackTrace();
        return frames.length > 0 && "executeScoped".equals(frames[0].getMethodName());
    }

    @Test
    public void aStatementCanceledWhileItWaitsForItsConnectionDoesNotRun() throws Exception {
        try (DirectConnection connection = new DirectConnection(engine);
             Statement held = connection.createStatement();
             Statement waiting = connection.createStatement()) {
            final String[] answers = new String[2];
            final Thread holder = new Thread(new Runnable() {
                @Override
                public void run() {
                    try (ResultSet rows = held.executeQuery("SELECT d.PUBLIC.hold(1)")) {
                        answers[0] = rows.next() ? rows.getString(1) : "no row";
                    } catch (final SQLException refused) {
                        answers[0] = "REFUSED " + refused.getMessage();
                    }
                }
            }, "held-statement");
            holder.setDaemon(true);
            holder.start();
            BoundedWait.await(reached);
            final Thread waiter = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        answers[1] = "count " + waiting.executeUpdate("INSERT INTO d.PUBLIC.t VALUES (8)");
                    } catch (final SQLException refused) {
                        answers[1] = refused.getErrorCode() + " " + refused.getSQLState() + " "
                            + refused.getMessage();
                    }
                }
            }, "waiting-statement");
            waiter.setDaemon(true);
            waiter.start();
            final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
            while (!waitsForItsConnection(waiter)) {
                if (System.nanoTime() > deadline || !waiter.isAlive()) {
                    fail("the second statement never waited for its connection: " + answers[1]);
                }
                Thread.yield();
            }

            waiting.cancel();

            release.countDown();
            BoundedWait.join(holder);
            BoundedWait.join(waiter);
            assertEquals("1", answers[0], "the statement it waited for runs to its end");
            assertEquals("604 57014 SQL execution canceled", answers[1]);
            try (ResultSet rows = waiting.executeQuery("SELECT COUNT(*) FROM d.PUBLIC.t")) {
                assertTrue(rows.next());
                assertEquals(0, rows.getInt(1), "the canceled statement wrote nothing");
            }
            assertEquals(1, waiting.executeUpdate("INSERT INTO d.PUBLIC.t VALUES (9)"),
                "the statement's object runs its next statement");
        }
    }
}
