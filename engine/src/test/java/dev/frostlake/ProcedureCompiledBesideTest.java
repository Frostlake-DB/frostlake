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
 * A CREATE PROCEDURE of a block compiles a body written in SQL sharing the engine, as a query reads, and takes its
 * database alone only to store the procedure ({@code concurrency.parallelWrites}): what it answers, what it
 * refuses and what it leaves behind are what an engine whose statements run one at a time gives.
 */
public class ProcedureCompiledBesideTest {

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
    public void proceduresOfABlockAreMadeAsWhereStatementsRunOneAtATime() {
        final String[] script = {
            "BEGIN CREATE PROCEDURE p1() RETURNS INT LANGUAGE SQL AS $$ BEGIN RETURN (SELECT COUNT(*) FROM read_t); END $$; END",
            "CALL p1()",
            "BEGIN CREATE OR REPLACE PROCEDURE p1() RETURNS INT LANGUAGE SQL AS $$ DECLARE n INT; "
                + "BEGIN SELECT SUM(k) INTO :n FROM read_t; RETURN n; END $$; END",
            "CALL p1()",
            "BEGIN CREATE PROCEDURE p1() RETURNS INT LANGUAGE SQL AS $$ BEGIN RETURN 1; END $$; END",
            "BEGIN CREATE PROCEDURE IF NOT EXISTS p1() RETURNS INT LANGUAGE SQL AS $$ BEGIN RETURN 7; END $$; END",
            "CALL p1()",
            "BEGIN CREATE OR REPLACE PROCEDURE p1() RETURNS INT LANGUAGE SQL AS $$ SELECT 1 $$; END",
            "BEGIN CREATE OR REPLACE PROCEDURE p1() RETURNS INT LANGUAGE SQL AS $$ DECLARE a INT; a INT; "
                + "BEGIN RETURN 1; END $$; END",
            "BEGIN CREATE OR REPLACE PROCEDURE p1() RETURNS INT LANGUAGE SQL AS $$ $$; END",
            "BEGIN CREATE OR REPLACE PROCEDURE p1() RETURNS INT LANGUAGE SQL AS $$ BEGIN RETURN 1 ^ 2; END $$; END",
            "CALL p1()",
            "BEGIN CREATE PROCEDURE p2(a INT, b VARCHAR) RETURNS VARCHAR LANGUAGE SQL AS $$ BEGIN "
                + "INSERT INTO read_t VALUES (:a, :b); RETURN b || a; END $$; "
                + "CREATE PROCEDURE p2(a INT) RETURNS INT LANGUAGE SQL AS $$ BEGIN RETURN a + 1; END $$; END",
            "CALL p2(9, 'z')",
            "CALL p2(9)",
            "SELECT COUNT(*), SUM(k) FROM read_t",
            "BEGIN CREATE PROCEDURE d.public.p3() RETURNS TABLE (k INT) LANGUAGE SQL AS $$ DECLARE r RESULTSET "
                + "DEFAULT (SELECT k FROM read_t ORDER BY k); BEGIN RETURN TABLE(r); END $$; END",
            "CALL p3()",
            "BEGIN CREATE PROCEDURE p4() RETURNS INT LANGUAGE SQL EXECUTE AS CALLER AS $$ BEGIN "
                + "CREATE OR REPLACE VIEW pv AS SELECT k FROM read_t; RETURN (SELECT COUNT(*) FROM pv); END $$; END",
            "CALL p4()",
            "BEGIN CREATE PROCEDURE p5() RETURNS INT LANGUAGE JAVASCRIPT AS $$ return 5; $$; END",
            "DECLARE n INT; BEGIN CREATE OR REPLACE PROCEDURE p6() RETURNS INT LANGUAGE SQL AS $$ BEGIN RETURN 6; END $$; "
                + "CALL p6() INTO :n; RETURN n; END",
            "SELECT procedure_name, argument_signature FROM information_schema.procedures "
                + "WHERE procedure_schema = 'PUBLIC' ORDER BY 1, 2",
        };
        for (final String statement : script) {
            same(statement);
        }
    }

    @Test
    public void proceduresAreMadeWhileAnotherSessionChangesTheCatalog() throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicBoolean done = new AtomicBoolean();
        final SessionContext other = engine.createSession();
        engine.execute("USE d.PUBLIC", other);
        final Thread changing = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    for (int i = 1; !done.get(); i++) {
                        engine.execute("BEGIN CREATE OR REPLACE VIEW moving AS SELECT k + " + i
                            + " AS k FROM read_t; END", other);
                    }
                } catch (final Throwable e) {
                    failed.set(e);
                }
            }
        });
        changing.start();
        try {
            for (int i = 0; i < 200; i++) {
                engine.execute("BEGIN CREATE OR REPLACE PROCEDURE made() RETURNS INT LANGUAGE SQL AS $$ BEGIN "
                    + "RETURN " + i + " + (SELECT COUNT(*) FROM read_t); END $$; END", writer);
                assertEquals("[[" + (i + 3) + "]]", answer(engine, writer, "CALL made()"));
            }
        } finally {
            done.set(true);
            changing.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        }
        assertNull(failed.get(), String.valueOf(failed.get()));
    }
}
