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
package dev.frostlake.replication;

import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.DatabaseHttpServer;
import dev.frostlake.http.SessionContext;
import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.TableRowsState;
import dev.frostlake.storage.TableStorage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A primary changed at random by every kind of statement that changes a table's rows, its shape or its name, and a
 * secondary refreshed from it over HTTP in between, which is sent the changed tables only: after each refresh every
 * table and every stream of the secondary answers as the primary's does, and after a restart it holds the very rows
 * it held, from its write-ahead log and its checkpoints. {@code -Dreplication.steps} makes a run
 * longer.
 */
public class ReplicationChangedTablesTest {

    private static final int TABLES = 6;

    private DatabaseHttpServer server;
    private SessionContext session;
    private ReplicaTestAccount secondary;
    private Properties settings;
    private boolean parallel;
    private long kept;

    @TempDir
    Path dir;

    @AfterEach
    public void tearDown() {
        if (secondary != null) {
            secondary.close();
        }
        if (server != null) {
            server.stop();
        }
    }

    private void start(final boolean parallelWrites) throws IOException {
        final EngineConfig config = ReplicationAccounts.config(ReplicaTestAccount.ORGANIZATION, "PRIM", "LOCPRIM");
        config.setProperty(EngineConfig.PROP_HTTP_PORT, "0");
        config.setProperty(EngineConfig.PROP_REPLICATION_REGISTER, "false");
        config.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        server = new DatabaseHttpServer(config);
        server.start();
        session = server.getEngine().getOrCreateSession("setup");
        // Made first: a data directory that holds anything else before its engine starts reads as a former version's.
        Files.createDirectories(dir.resolve("stages"));
        parallel = parallelWrites;
        settings = new Properties();
        settings.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        settings.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        settings.setProperty(EngineConfig.PROP_REPLICATION_PEER_PREFIX + "REPORG.PRIM",
            "http://localhost:" + server.getPort());
        settings.setProperty(EngineConfig.PROP_REPLICATION_REGISTER, "false");
        secondary = ReplicaTestAccount.open("SEC", parallelWrites, settings);
    }

    /** Runs a statement on the primary; one the table of the moment does not take is let be. */
    private boolean run(final String sql) {
        try {
            server.getEngine().executeQuery(sql, session);
            return true;
        } catch (final RuntimeException refused) {
            return false;
        }
    }

    /** One change of a table, or of two. */
    private void change(final Random random, final int step) {
        final String t = "t" + random.nextInt(TABLES);
        final String other = "t" + random.nextInt(TABLES);
        final String some = " WHERE MOD(id, 3) = " + random.nextInt(3);
        final String[][] changes = {
            {"INSERT INTO " + t + " (id, v) SELECT SEQ4(), 's" + step + "' FROM TABLE(GENERATOR(ROWCOUNT => 20))"},
            {"UPDATE " + t + " SET v = 'u" + step + "'" + some},
            {"DELETE FROM " + t + some},
            {"TRUNCATE TABLE " + t},
            {"ALTER TABLE " + t + " ADD COLUMN c" + step + " INT DEFAULT " + step},
            {"ALTER TABLE " + t + " DROP COLUMN v", "ALTER TABLE " + t + " ADD COLUMN v VARCHAR"},
            {"ALTER TABLE " + t + " RENAME COLUMN v TO w", "ALTER TABLE " + t + " RENAME COLUMN w TO v"},
            {"ALTER TABLE " + t + " SWAP WITH " + other},
            {"ALTER TABLE " + t + " RENAME TO moved", "ALTER TABLE " + other + " RENAME TO " + t,
                "ALTER TABLE moved RENAME TO " + other},
            {"CREATE OR REPLACE TABLE " + t + " CLONE " + other},
            {"CREATE OR REPLACE TABLE " + t + " AS SELECT id, v FROM " + other},
            {"DROP TABLE " + t, "UNDROP TABLE " + t},
            {"BEGIN", "DELETE FROM " + t, "ROLLBACK"},
            {"BEGIN", "INSERT INTO " + t + " (id) VALUES (" + step + ")", "UPDATE " + other + " SET v = 'tx'" + some,
                "COMMIT"},
            {"MERGE INTO " + t + " a USING (SELECT DISTINCT id FROM " + other + ") b ON a.id = b.id WHEN MATCHED THEN"
                + " UPDATE SET v = 'm" + step + "' WHEN NOT MATCHED THEN INSERT (id) VALUES (b.id)"},
            {"INSERT OVERWRITE INTO " + t + " (id, v) SELECT id, v FROM " + other},
            {"INSERT INTO taken SELECT id FROM s" + random.nextInt(2)},
            {"ALTER TABLE " + t + " ALTER COLUMN id SET DATA TYPE NUMBER(38, 0)"},
            {"DROP TABLE " + t, "CREATE TABLE " + t + " (id INT, v VARCHAR)"},
            {"ALTER TABLE " + t + " CLUSTER BY (id)"},
            {"COMMENT ON TABLE " + t + " IS 'c" + step + "'"},
            {"ALTER TABLE " + t + " ADD COLUMN IF NOT EXISTS n INT AUTOINCREMENT"},
            {"ALTER DYNAMIC TABLE fresh REFRESH"},
            {"CREATE OR REPLACE SCHEMA beside CLONE public"}
        };
        for (final String sql : changes[random.nextInt(changes.length)]) {
            run(sql);
        }
    }

    private static List<String> rows(final ResultSet answer) {
        final List<String> rows = new ArrayList<>();
        for (final Row row : answer.getRows()) {
            rows.add(String.valueOf(row.getValues()));
        }
        Collections.sort(rows);
        return rows;
    }

    private void assertSame(final long seed, final int step) {
        String refreshed = secondary.say("ALTER DATABASE d_r REFRESH");
        if (refreshed.startsWith("REFUSED Dangling references in the snapshot.")) {
            // A stream whose table was replaced refuses every refresh until it is made again.
            run("DROP SCHEMA beside");
            run("CREATE OR REPLACE STREAM s0 ON TABLE t0");
            run("CREATE OR REPLACE STREAM s1 ON TABLE t1");
            refreshed = secondary.say("ALTER DATABASE d_r REFRESH");
        }
        assertEquals("Statement executed successfully.", refreshed, "seed " + seed + " step " + step);
        kept += secondary.refreshed("D_R").rowsShared();
        final String at = "seed " + seed + " step " + step + " ";
        for (final String schema : new String[] {"public", "beside"}) {
            for (final String name : new String[] {"t0", "t1", "t2", "t3", "t4", "t5", "taken", "fresh"}) {
                final String from = "." + schema + "." + name;
                assertEquals(text(true, from), text(false, from), at + from);
            }
        }
        for (final String stream : new String[] {".public.s0", ".public.s1"}) {
            assertEquals(text(true, stream), text(false, stream), at + stream);
        }
    }

    /** Every row the secondary's tables hold, in order and with its identity. */
    private String held() {
        final StringBuilder out = new StringBuilder();
        for (final Schema schema : secondary.engine().getCatalog().databaseExact("D_R").getAllSchemas()) {
            for (final Table table : schema.allTables()) {
                final TableStorage storage = secondary.engine().getStorageEngine().getSharedTableStorage(
                    QualifiedName.key("D_R", schema.getName(), table.getName()));
                out.append(schema.getName()).append('.').append(table.getName()).append('=');
                if (storage != null) {
                    final TableRowsState rows = storage.rowsState();
                    for (int i = 0; i < rows.size(); i++) {
                        out.append(rows.id(i)).append(rows.row(i).getValues());
                    }
                }
                out.append('\n');
            }
        }
        return out.toString();
    }

    private void restart(final String at) {
        final String before = held();
        secondary.close();
        secondary = ReplicaTestAccount.open("SEC", parallel, settings);
        assertEquals("[]", String.valueOf(secondary.engine().getWalReplayFailures()), at);
        assertEquals(before, held(), at);
    }

    private String text(final boolean onPrimary, final String from) {
        try {
            return String.valueOf(rows(onPrimary
                ? server.getEngine().executeQuery("SELECT * FROM d" + from, session)
                : secondary.engine().executeQuery("SELECT * FROM d_r" + from)));
        } catch (final RuntimeException refused) {
            return "refused";
        }
    }

    @ParameterizedTest
    @CsvSource({"1, false", "2, true", "3, false", "4, true"})
    public void theSecondaryAnswersAsItsPrimaryAfterEveryRefresh(final long seed, final boolean parallelWrites)
            throws IOException {
        start(parallelWrites);
        assertTrue(run("CREATE DATABASE d") && run("USE SCHEMA d.public"));
        for (int t = 0; t < TABLES; t++) {
            assertTrue(run("CREATE TABLE t" + t + " AS SELECT SEQ4() AS id, 'first' AS v"
                + " FROM TABLE(GENERATOR(ROWCOUNT => " + (10 + t) + "))"));
        }
        assertTrue(run("CREATE TABLE taken (id INT)") && run("CREATE STREAM s0 ON TABLE t0")
            && run("CREATE STREAM s1 ON TABLE t1") && run("CREATE DYNAMIC TABLE fresh TARGET_LAG = '1 day'"
                + " WAREHOUSE = compute_wh AS SELECT COUNT(*) AS c FROM t2")
            && run("ALTER DATABASE d ENABLE REPLICATION TO ACCOUNTS reporg.sec"));
        secondary.run("CREATE DATABASE d_r AS REPLICA OF reporg.prim.d");
        final Random random = new Random(seed);
        final int steps = Integer.getInteger("replication.steps", 60).intValue();
        for (int step = 0; step < steps; step++) {
            for (int i = random.nextInt(3); i >= 0; i--) {
                change(random, step);
            }
            assertSame(seed, step);
            if (step % 23 == 11) {
                secondary.engine().checkpoint();
            }
            if (step % 10 == 9) {
                restart("seed " + seed + " step " + step);
            }
        }
        assertTrue(kept > 0, "some rows were never sent again");
    }

    /** Moves amounts between the rows of two tables, in one transaction each, until told to stop. */
    private Thread mover(final int number, final AtomicBoolean stop, final AtomicInteger moved) {
        final SessionContext own = server.getEngine().createSession();
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                final Random random = new Random(number);
                while (!stop.get()) {
                    final int amount = random.nextInt(9) + 1;
                    final boolean forth = random.nextBoolean();
                    try {
                        server.getEngine().executeQuery("BEGIN", own);
                        server.getEngine().executeQuery("UPDATE d.public.a SET n = n " + (forth ? "- " : "+ ") + amount
                            + " WHERE id = " + number, own);
                        server.getEngine().executeQuery("UPDATE d.public.b SET n = n " + (forth ? "+ " : "- ") + amount
                            + " WHERE id = " + number, own);
                        server.getEngine().executeQuery("COMMIT", own);
                        moved.incrementAndGet();
                    } catch (final RuntimeException lost) {
                        try {
                            server.getEngine().executeQuery("ROLLBACK", own);
                        } catch (final RuntimeException none) {
                            continue;
                        }
                    }
                }
            }
        });
        thread.start();
        return thread;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void refreshesBesideWritersAreWholeAndTheLastOneIsCurrent(final boolean parallelWrites) throws Exception {
        start(parallelWrites);
        assertTrue(run("CREATE DATABASE d") && run("CREATE TABLE d.public.a AS SELECT SEQ4() AS id, 1000 AS n"
            + " FROM TABLE(GENERATOR(ROWCOUNT => 50))") && run("CREATE TABLE d.public.b AS SELECT * FROM d.public.a")
            && run("CREATE TABLE d.public.still AS SELECT 1 AS i")
            && run("ALTER DATABASE d ENABLE REPLICATION TO ACCOUNTS reporg.sec"));
        secondary.run("CREATE DATABASE d_r AS REPLICA OF reporg.prim.d", "ALTER DATABASE d_r REFRESH");
        for (int round = 0; round < Integer.getInteger("replication.rounds", 3).intValue(); round++) {
            final AtomicBoolean stop = new AtomicBoolean();
            final AtomicInteger moved = new AtomicInteger();
            final List<Thread> movers = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                movers.add(mover(i, stop, moved));
            }
            try {
                for (int i = 0; i < 25 || moved.get() < 20; i++) {
                    secondary.run("ALTER DATABASE d_r REFRESH");
                    assertEquals("100000", secondary.say("SELECT (SELECT SUM(n) FROM d_r.public.a)"
                        + " + (SELECT SUM(n) FROM d_r.public.b)"), "round " + round);
                }
            } finally {
                stop.set(true);
                for (final Thread thread : movers) {
                    thread.join(60_000);
                }
            }
            secondary.run("ALTER DATABASE d_r REFRESH");
            assertEquals(text(true, ".public.a") + text(true, ".public.b"),
                text(false, ".public.a") + text(false, ".public.b"), "round " + round);
        }
    }
}
