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
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A CREATE VIEW of a block compiles its body sharing the engine, as a query reads, and takes its database alone
 * only to store the view ({@code concurrency.parallelWrites}): what it answers, what it refuses and what it
 * leaves behind are what an engine whose statements run one at a time gives.
 */
public class ViewCompiledBesideTest {

    private static final long PATIENCE_SECONDS = 120;

    private ConcurrentDatabaseEngine engine;
    private ConcurrentDatabaseEngine serial;
    private SessionContext writer;
    private SessionContext one;

    @BeforeEach
    public void setUp() {
        engine = engine(true);
        serial = engine(false);
        writer = prepared(engine);
        one = prepared(serial);
    }

    private static ConcurrentDatabaseEngine engine(final boolean parallelWrites) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        return new ConcurrentDatabaseEngine(new EngineConfig(properties));
    }

    private static SessionContext prepared(final ConcurrentDatabaseEngine on) {
        final SessionContext in = on.createSession();
        on.execute("CREATE DATABASE d", in);
        on.execute("CREATE DATABASE e", in);
        on.execute("CREATE TABLE e.public.far (k INT, name VARCHAR)", in);
        on.execute("USE d.PUBLIC", in);
        on.execute("CREATE TABLE read_t (k INT, name VARCHAR)", in);
        on.execute("INSERT INTO read_t VALUES (1, 'a'), (2, 'b'), (3, 'c')", in);
        return in;
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
        serial.shutdown();
    }

    /** What a statement answers: its rows as text, or the sentence it is refused with. */
    private static String answer(final ConcurrentDatabaseEngine on, final SessionContext in, final String sql) {
        try {
            final List<String> rows = new ArrayList<String>();
            for (final Row row : on.executeQuery(sql, in).getRows()) {
                rows.add(String.valueOf(row.getValues()));
            }
            return rows.toString();
        } catch (final RuntimeException refused) {
            return "refused: " + refused.getMessage();
        }
    }

    private void same(final String sql) {
        assertEquals(answer(serial, one, sql), answer(engine, writer, sql), sql);
    }

    @Test
    public void viewsOfABlockAreMadeAsWhereStatementsRunOneAtATime() {
        final String[] script = {
            "BEGIN CREATE VIEW v1 AS SELECT k, k * 2 AS d FROM read_t; END",
            "SELECT * FROM v1 ORDER BY k",
            "BEGIN CREATE OR REPLACE VIEW v1 (a, b) AS SELECT k, name FROM read_t; END",
            "SELECT a, b FROM v1 ORDER BY a",
            "BEGIN CREATE VIEW IF NOT EXISTS v1 AS SELECT nope FROM nowhere; END",
            "BEGIN CREATE VIEW v1 AS SELECT 1 AS x; END",
            "BEGIN CREATE OR REPLACE VIEW v1 AS SELECT missing FROM read_t; END",
            "BEGIN CREATE OR REPLACE VIEW v1 AS SELECT k FROM nowhere; END",
            "SELECT a, b FROM v1 ORDER BY a",
            "BEGIN CREATE VIEW v2 AS SELECT * FROM v1 WHERE a > 1; CREATE VIEW v3 AS SELECT COUNT(*) AS n FROM v2; END",
            "SELECT n FROM v3",
            "BEGIN CREATE VIEW d.public.v4 (a) AS SELECT k, k FROM read_t; END",
            "BEGIN CREATE VIEW v5 AS SELECT k, k FROM read_t; END",
            "BEGIN CREATE SECURE VIEW d.public.v6 COMMENT = 'six' AS SELECT f.k FROM e.public.far f JOIN read_t r ON r.k = f.k; END",
            "BEGIN CREATE TEMPORARY VIEW tv AS SELECT name FROM read_t; END",
            "SELECT name FROM tv ORDER BY name",
            "BEGIN CREATE RECURSIVE VIEW rv (n) AS SELECT 1 UNION ALL SELECT n + 1 FROM rv WHERE n < 3; END",
            "SELECT n FROM rv ORDER BY n",
            "DECLARE n INT; BEGIN CREATE OR REPLACE VIEW v7 AS SELECT k + 1 AS k1 FROM read_t; "
                + "SELECT SUM(k1) INTO :n FROM v7; RETURN n; END",
            "DESCRIBE VIEW v1",
            "DESCRIBE VIEW v6",
            "DESCRIBE VIEW v7",
            "SELECT table_name FROM information_schema.views WHERE table_schema = 'PUBLIC' ORDER BY table_name",
        };
        for (final String statement : script) {
            same(statement);
        }
    }

    @Test
    public void viewsAreMadeWhileAnotherSessionChangesTheTablesTheyRead() throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicBoolean done = new AtomicBoolean();
        final SessionContext other = engine.createSession();
        engine.execute("USE d.PUBLIC", other);
        engine.execute("CREATE TABLE shape (c0 INT)", other);
        final Thread changing = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    for (int i = 1; !done.get(); i++) {
                        engine.execute("BEGIN ALTER TABLE shape ADD COLUMN c" + i + " INT; END", other);
                    }
                } catch (final Throwable e) {
                    failed.set(e);
                }
            }
        });
        changing.start();
        try {
            for (int i = 0; i < 200; i++) {
                engine.execute("BEGIN CREATE OR REPLACE VIEW sv AS SELECT * FROM shape; END", writer);
                // The view holds the columns of a table as it stood: the first of them, whatever was added since.
                assertEquals("[[C0]]", answer(engine, writer,
                    "SELECT column_name FROM information_schema.columns WHERE table_name = 'SV' "
                        + "AND ordinal_position = 1"));
            }
        } finally {
            done.set(true);
            changing.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        }
        assertNull(failed.get(), String.valueOf(failed.get()));
        // With nothing changing any more, a view made now holds every column the table has.
        engine.execute("BEGIN CREATE OR REPLACE VIEW sv AS SELECT * FROM shape; END", writer);
        assertEquals(answer(engine, writer, "SELECT COUNT(*) FROM information_schema.columns "
            + "WHERE table_name = 'SHAPE'"), answer(engine, writer, "SELECT COUNT(*) FROM information_schema.columns "
            + "WHERE table_name = 'SV'"));
    }
}
