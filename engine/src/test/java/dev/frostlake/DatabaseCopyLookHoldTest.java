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


package dev.frostlake;

import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.metastore.model.Stream;
import dev.frostlake.persistence.DatabaseCopy;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.RowsLocked;
import dev.frostlake.storage.TableStorage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the look of a database's copy holds where sessions apply their changes beside each other: it reads as a
 * request that holds the engine's data does, sharing the rows of every table, stream and dynamic table of the
 * database from before it takes anything of them to its end. A statement that applies rows holds alone the rows
 * of every table it writes before it writes any - a commit over two tables, a statement that inserts into several
 * tables and a dynamic table's publication alike - so the look waits for one that is part-way and finds what it
 * wrote to each of its tables, and a query runs beside the look.
 */
public class DatabaseCopyLookHoldTest {

    private ConcurrentDatabaseEngine concurrent;

    private DatabaseEngine start() {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, "true");
        concurrent = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        final SessionContext session = concurrent.createSession();
        concurrent.execute("CREATE DATABASE src", session);
        concurrent.execute("CREATE TABLE src.public.a (bal INT)", session);
        concurrent.execute("CREATE TABLE src.public.b (bal INT)", session);
        concurrent.execute("INSERT INTO src.public.a VALUES (1000)", session);
        concurrent.execute("INSERT INTO src.public.b VALUES (0)", session);
        return concurrent.getEngine();
    }

    @AfterEach
    public void stop() {
        if (concurrent != null) {
            concurrent.shutdown();
        }
    }

    private static void await(final CountDownLatch latch, final String what) throws InterruptedException {
        assertTrue(latch.await(2, TimeUnit.MINUTES), what);
    }

    private static void join(final Thread thread) throws InterruptedException {
        thread.join(TimeUnit.MINUTES.toMillis(2));
        assertFalse(thread.isAlive(), "the thread \"" + thread.getName() + "\" did not end");
    }

    private TableStorage rows(final DatabaseEngine engine, final String table) {
        return engine.getStorageEngine().getSharedTableStorage(QualifiedName.key("SRC", "PUBLIC", table));
    }

    /** The first value of a copied table's only row, as text. */
    private static String balance(final DatabaseCopy copy, final String table) {
        return String.valueOf(copy.table("PUBLIC", table).rows().get(0).getValue(0));
    }

    /**
     * Takes a copy while another thread holds some rows alone, as a statement that applies to them does, and lets
     * that thread write and let go once the look is seen waiting for one of them.
     *
     * @param held     the rows the other thread holds, all taken before it writes
     * @param applying what it writes while it holds them
     * @return the copy
     */
    private DatabaseCopy copiedAcross(final DatabaseEngine engine, final List<RowsLocked> held,
                                      final Runnable applying) throws InterruptedException {
        final EngineAccess access = engine.access();
        final CountDownLatch holds = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final Thread applier = new Thread(new Runnable() {
            @Override
            public void run() {
                access.engineLock().readLock().lock();
                for (final RowsLocked rows : held) {
                    rows.rowsLock().writeLock().lock();
                }
                try {
                    holds.countDown();
                    if (!release.await(2, TimeUnit.MINUTES)) {
                        throw new IllegalStateException("never let on");
                    }
                    applying.run();
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } catch (final Throwable failed) {
                    failure.set(failed);
                } finally {
                    for (final RowsLocked rows : held) {
                        rows.rowsLock().writeLock().unlock();
                    }
                    access.engineLock().readLock().unlock();
                }
            }
        }, "applier");
        applier.start();
        await(holds, "the applier never held its rows");
        final AtomicReference<DatabaseCopy> copy = new AtomicReference<DatabaseCopy>();
        final Thread copying = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    copy.set(engine.copyOfDatabase("SRC"));
                } catch (final Throwable failed) {
                    failure.set(failed);
                }
            }
        }, "copier");
        copying.start();
        // The look stands in the queue for rows the applier holds: it reads nothing of them before the applier ends.
        final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
        boolean queued = false;
        while (!queued) {
            assertTrue(System.nanoTime() < deadline && copying.isAlive(), "the look never came to wait for the rows");
            for (final RowsLocked rows : held) {
                queued = queued || rows.rowsLock().hasQueuedThreads();
            }
            Thread.yield();
        }
        assertNull(copy.get());
        release.countDown();
        join(applier);
        join(copying);
        assertNull(failure.get());
        return copy.get();
    }

    @Test
    public void aStatementThatWritesTwoTablesIsInTheCopyWholeThoughTheLookArrivesWhileItApplies()
            throws InterruptedException {
        final DatabaseEngine engine = start();
        final TableStorage a = rows(engine, "A");
        final TableStorage b = rows(engine, "B");
        final List<RowsLocked> held = new ArrayList<RowsLocked>();
        held.add(a);
        held.add(b);
        final DatabaseCopy copy = copiedAcross(engine, held, new Runnable() {
            @Override
            public void run() {
                // A transfer between the two tables, as a commit or a statement over both applies it.
                a.update(0, new Row(Long.valueOf(900)));
                b.update(0, new Row(Long.valueOf(100)));
            }
        });
        assertEquals("900/100", balance(copy, "A") + "/" + balance(copy, "B"));
    }

    @Test
    public void theLookWaitsForTheSecondTableOfAStatementAsForItsFirst() throws InterruptedException {
        final DatabaseEngine engine = start();
        final TableStorage a = rows(engine, "A");
        final TableStorage b = rows(engine, "B");
        // Only the table the look reaches last is held: the look has taken the other by then, and still waits.
        final List<RowsLocked> held = new ArrayList<RowsLocked>();
        held.add(b);
        final DatabaseCopy copy = copiedAcross(engine, held, new Runnable() {
            @Override
            public void run() {
                b.update(0, new Row(Long.valueOf(100)));
            }
        });
        assertEquals("1000/100", balance(copy, "A") + "/" + balance(copy, "B"));
        assertEquals("1000", String.valueOf(a.getRow(0).getValue(0)));
    }

    @Test
    public void theLookWaitsForADynamicTablesPublication() throws InterruptedException {
        final DatabaseEngine engine = start();
        final SessionContext session = concurrent.createSession();
        concurrent.execute("CREATE WAREHOUSE look_wh", session);
        concurrent.execute("CREATE DYNAMIC TABLE src.public.dt TARGET_LAG = '1 hour' WAREHOUSE = look_wh"
            + " AS SELECT bal FROM src.public.a", session);
        final DynamicTable dynamicTable = engine.getCatalog().databaseExact("SRC").schemaExact("PUBLIC")
            .getDynamicTable("DT");
        final List<RowsLocked> held = new ArrayList<RowsLocked>();
        held.add(dynamicTable);
        final DatabaseCopy copy = copiedAcross(engine, held, new Runnable() {
            @Override
            public void run() {
                // Nothing is written: the hold alone is what a publication has while it puts its rows in place.
                dynamicTable.countPublication();
            }
        });
        assertEquals(2L, copy.rowCount());
    }

    @Test
    public void theLookWaitsForAStreamsRecordsToBeWritten() throws InterruptedException {
        final DatabaseEngine engine = start();
        final SessionContext session = concurrent.createSession();
        concurrent.execute("CREATE STREAM src.public.s ON TABLE src.public.a", session);
        final Stream stream = engine.getCatalog().databaseExact("SRC").schemaExact("PUBLIC").getStream("S");
        final List<RowsLocked> held = new ArrayList<RowsLocked>();
        held.add(stream);
        final DatabaseCopy copy = copiedAcross(engine, held, new Runnable() {
            @Override
            public void run() {
                // Held as a statement that records a change of the stream's table holds it.
                Thread.yield();
            }
        });
        assertEquals(2L, copy.rowCount());
    }

    @Test
    public void aQueryThatHoldsTheDataRunsBesideTheLook() throws InterruptedException {
        final DatabaseEngine engine = start();
        final EngineAccess access = engine.access();
        final CountDownLatch holds = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        // What a query holds that reads holding the data: the engine and all of the data, shared, and the rows it read.
        final Thread reading = new Thread(new Runnable() {
            @Override
            public void run() {
                access.lockShared();
                try {
                    rows(engine, "A").scan();
                    holds.countDown();
                    release.await(2, TimeUnit.MINUTES);
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } finally {
                    access.unlockShared();
                }
            }
        }, "reader");
        reading.start();
        await(holds, "the reader never held the data");
        // Taken on this thread while the query still holds what it holds: it comes back, so it did not wait for it.
        final DatabaseCopy copy = engine.copyOfDatabase("SRC");
        assertEquals(2L, copy.rowCount());
        assertTrue(reading.isAlive());
        release.countDown();
        join(reading);
    }
}
