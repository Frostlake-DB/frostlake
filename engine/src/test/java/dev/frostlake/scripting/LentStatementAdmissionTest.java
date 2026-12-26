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

package dev.frostlake.scripting;

import com.snowflake.snowpark_java.Session;

import dev.frostlake.BoundedWait;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.LentScope;
import dev.frostlake.executor.udf.HandlerCall;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The engine itself decides whether a thread's statements run under what another thread's statement holds: only a
 * stored procedure's handler that is running lends, so a thread that names no such run, or one that has ended, is
 * refused, and a session made outside a handler sends another thread's statement as a statement of its own, which
 * waits for the engine as any does.
 */
public class LentStatementAdmissionTest {

    /** Far beyond any wait of a run that works. */
    private static final long PATIENCE_SECONDS = 300;

    private DatabaseEngine engine;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        engine.execute("CREATE DATABASE d");
        engine.execute("CREATE TABLE d.PUBLIC.t (i INT)");
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private long rows() {
        return engine.executeQuery("SELECT * FROM d.PUBLIC.t").getRowCount();
    }

    /** Runs the work on a thread of its own and answers what it raised, or null. */
    private static Throwable onAnotherThread(final Runnable work) throws InterruptedException {
        final AtomicReference<Throwable> met = new AtomicReference<Throwable>();
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    work.run();
                } catch (final Throwable raised) {
                    met.set(raised);
                }
            }
        }, "lent-to");
        thread.start();
        BoundedWait.join(thread);
        return met.get();
    }

    @Test
    public void aScopeTakenOutsideAHandlersRunLendsNothing() {
        final LentScope outside = engine.lendableScope();
        final IllegalStateException refused = assertThrows(IllegalStateException.class, new Executable() {
            @Override
            public void execute() {
                engine.beginLentStatement(outside);
            }
        });
        assertEquals("A statement runs under what another thread's statement holds only while a stored procedure's"
            + " handler runs on that thread", refused.getMessage());
        assertEquals(refused.getMessage(), assertThrows(IllegalStateException.class, new Executable() {
            @Override
            public void execute() {
                engine.beginLentStatement(null);
            }
        }).getMessage());
        // Nothing was begun: the thread's next statement takes the engine as any does.
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (1)");
        assertEquals(1, rows());
    }

    @Test
    public void aRunThatHasEndedLendsNothing() throws InterruptedException {
        final HandlerCall run = HandlerCall.begin();
        final LentScope scope;
        try {
            scope = engine.lendableScope();
        } finally {
            run.end();
        }
        final Throwable met = onAnotherThread(new Runnable() {
            @Override
            public void run() {
                engine.beginLentStatement(scope);
                try {
                    engine.execute("INSERT INTO d.PUBLIC.t VALUES (1)");
                } finally {
                    engine.endLentStatement();
                }
            }
        });
        assertEquals(UnsupportedOperationException.class, met == null ? null : met.getClass());
        assertEquals(HandlerCall.ENDED, met.getMessage());
        assertEquals(0, rows());
    }

    @Test
    public void aRunUnderWayLendsWhatItsThreadHolds() throws InterruptedException {
        final HandlerCall run = HandlerCall.begin();
        final Throwable met;
        try {
            final LentScope scope = engine.lendableScope();
            // The engine's monitor, as the thread of a CALL holds it while its handler waits for a thread.
            synchronized (engine) {
                met = onAnotherThread(new Runnable() {
                    @Override
                    public void run() {
                        engine.beginLentStatement(scope);
                        try {
                            engine.execute("INSERT INTO d.PUBLIC.t VALUES (1)");
                        } finally {
                            engine.endLentStatement();
                        }
                    }
                });
            }
        } finally {
            run.end();
        }
        assertNull(met, String.valueOf(met));
        assertEquals(1, rows());
    }

    @Test
    public void aSessionMadeOutsideAHandlerSendsAnotherThreadsStatementAsItsOwn() throws InterruptedException {
        final Session session = new Session(engine);
        final AtomicReference<Throwable> met = new AtomicReference<Throwable>();
        final Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    session.sql("INSERT INTO d.PUBLIC.t VALUES (1)").collect();
                } catch (final Throwable raised) {
                    met.set(raised);
                }
            }
        }, "worker");
        // Another statement's thread holds the engine: the worker's statement waits for it.
        synchronized (engine) {
            worker.start();
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PATIENCE_SECONDS);
            while (worker.getState() != Thread.State.BLOCKED) {
                if (!worker.isAlive()) {
                    fail("The statement ran beside the thread that holds the engine: " + met.get());
                }
                if (System.nanoTime() > deadline) {
                    fail("The worker neither ran nor waited for the engine");
                }
                Thread.onSpinWait();
            }
            assertEquals(0, rows(), "nothing is stored while the engine is held");
        }
        BoundedWait.join(worker);
        assertNull(met.get(), String.valueOf(met.get()));
        assertEquals(1, rows());
    }
}
