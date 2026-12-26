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

package dev.frostlake.features;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.EngineOnlyAnswers;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.jdbc.DirectConnection;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code query.correlatedSubqueries} is each engine's own: two engines of one process set differently judge one text
 * each by its setting, whatever holds the text - a query, a view, a dynamic table, a function, a procedure, a prepared
 * statement. What one engine stored under {@code any} is there on an engine started with the default: a table keeps
 * its rows, a view and a dynamic table their definitions, and reading the view or refreshing the dynamic table is
 * refused as the query itself is.
 */
public class CorrelatedSubquerySettingTest {

    private static final String VALUE = "SELECT id, (SELECT v FROM g WHERE g.id = f.id) AS x FROM f";
    private static final String LATERAL =
        "SELECT f.id, l.v FROM f LEFT JOIN LATERAL (SELECT v FROM g WHERE g.id = f.id) l";
    private static final String REFUSED =
        "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, position ";

    @TempDir
    Path dir;

    private DatabaseEngine restricted;
    private DatabaseEngine any;

    @BeforeEach
    public void startEngines() {
        restricted = seeded(new DatabaseEngine());
        any = seeded(new DatabaseEngine(config("any")));
    }

    @AfterEach
    public void stopEngines() {
        restricted.shutdown();
        any.shutdown();
    }

    private static EngineConfig config(final String setting) {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_QUERY_CORRELATED_SUBQUERIES, setting);
        return config;
    }

    private EngineConfig logged(final String setting) throws Exception {
        Files.createDirectories(dir.resolve("stages"));
        final EngineConfig config = config(setting);
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        return config;
    }

    private static DatabaseEngine seeded(final DatabaseEngine engine) {
        engine.execute("CREATE DATABASE d");
        engine.execute("USE SCHEMA d.PUBLIC");
        engine.execute("CREATE TABLE f (id INT)");
        engine.execute("INSERT INTO f VALUES (1), (3)");
        engine.execute("CREATE TABLE g (id INT, v INT)");
        engine.execute("INSERT INTO g VALUES (1, 50), (2, 60)");
        return engine;
    }

    private static String answer(final DatabaseEngine engine, final String sql) {
        return EngineOnlyAnswers.read(engine, sql);
    }

    @Test
    public void twoEnginesOfOneProcessJudgeOneTextEachByItsSetting() {
        for (int turn = 0; turn < 2; turn++) {
            assertEquals(REFUSED + "12", answer(restricted, VALUE + " ORDER BY id"));
            assertEquals("1|50 ;; 3|null", answer(any, VALUE + " ORDER BY id"));
            assertEquals("1|50", answer(restricted, LATERAL + " ORDER BY 1"));
            assertEquals("1|50 ;; 3|null", answer(any, LATERAL + " ORDER BY 1"));
        }
    }

    @Test
    public void theSettingIsOneOfItsTwoWords() {
        final EngineConfig config = config(" ANY ");
        assertEquals(Boolean.FALSE, config.isCorrelatedSubqueriesRestricted());
        config.setProperty(EngineConfig.PROP_QUERY_CORRELATED_SUBQUERIES, "all");
        assertEquals("query.correlatedSubqueries is 'restricted' or 'any', not 'all'",
            assertThrows(IllegalArgumentException.class, new Executable() {
                @Override
                public void execute() {
                    new DatabaseEngine(config);
                }
            }).getMessage());
    }

    @Test
    public void aViewAFunctionAProcedureAndADynamicTableJudgeByTheirEngine() {
        for (final DatabaseEngine engine : new DatabaseEngine[] {restricted, any}) {
            engine.execute("CREATE VIEW vw AS " + VALUE);
        }
        assertEquals("REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated inside VIEW "
                + "object: VW",
            answer(restricted, "SELECT * FROM vw ORDER BY id"));
        assertEquals("1|50 ;; 3|null", answer(any, "SELECT * FROM vw ORDER BY id"));
        final String dynamicTable = "CREATE DYNAMIC TABLE dt TARGET_LAG = '1 hour' WAREHOUSE = COMPUTE_WH AS " + VALUE;
        assertEquals(REFUSED + "84", answer(restricted, dynamicTable));
        any.execute(dynamicTable);
        assertEquals("1|50 ;; 3|null", answer(any, "SELECT * FROM dt ORDER BY id"));
        for (final DatabaseEngine engine : new DatabaseEngine[] {restricted, any}) {
            engine.execute("""
                CREATE PROCEDURE p() RETURNS VARCHAR LANGUAGE SQL AS
                $$
                BEGIN
                    LET n INT := (SELECT COUNT(x) FROM (SELECT (SELECT v FROM g WHERE g.id = f.id) AS x FROM f));
                    RETURN n::VARCHAR;
                EXCEPTION
                    WHEN OTHER THEN RETURN SQLCODE::VARCHAR;
                END;
                $$
                """);
        }
        assertEquals("2031", answer(restricted, "CALL p()"));
        assertEquals("1", answer(any, "CALL p()"));
        // A SQL function's body is held to the rules under either setting.
        final String body = "CREATE FUNCTION fn(k INT) RETURNS INT AS 'SELECT v FROM g WHERE g.id = k'";
        restricted.execute(body);
        any.execute(body);
        assertEquals(answer(restricted, "SELECT id, fn(id) FROM f"), answer(any, "SELECT id, fn(id) FROM f"));
    }

    @Test
    public void aPreparedStatementJudgesByItsEngine() throws Exception {
        final String sql = VALUE + " WHERE id < ? ORDER BY id";
        try (final Connection connection = new DirectConnection(any, false);
             final PreparedStatement prepared = connection.prepareStatement(sql)) {
            prepared.setInt(1, 9);
            try (final ResultSet rs = prepared.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(50, rs.getInt(2));
            }
        }
        try (final Connection connection = new DirectConnection(restricted, false);
             final PreparedStatement prepared = connection.prepareStatement(sql)) {
            prepared.setInt(1, 9);
            final SQLException refused = assertThrows(SQLException.class, new Executable() {
                @Override
                public void execute() throws SQLException {
                    prepared.executeQuery();
                }
            });
            assertEquals("SQL compilation error:\nUnsupported subquery type cannot be evaluated at line 1, position 12",
                refused.getMessage());
            assertEquals(2031, refused.getErrorCode());
            assertEquals("42601", refused.getSQLState());
        }
    }

    /** What an engine set to {@code any} stores: a view, a dynamic table and rows either setting computes otherwise. */
    private static void store(final DatabaseEngine engine) {
        engine.execute("CREATE VIEW vw AS " + VALUE);
        engine.execute("CREATE DYNAMIC TABLE dt TARGET_LAG = '1 hour' WAREHOUSE = COMPUTE_WH AS " + VALUE);
        engine.execute("CREATE TABLE kept AS " + VALUE);
        engine.execute("CREATE TABLE lat AS " + LATERAL);
        engine.execute("CREATE TABLE outcome (o VARCHAR)");
        engine.execute("""
            BEGIN
                SELECT id, (SELECT v FROM g WHERE g.id = f.id) AS x FROM f;
                INSERT INTO outcome VALUES ('answered');
            EXCEPTION
                WHEN OTHER THEN INSERT INTO outcome VALUES ('refused');
            END;
            """);
    }

    /** What a restricted engine makes of {@link #store}'s objects. */
    private static void assertStored(final DatabaseEngine engine) {
        engine.execute("USE SCHEMA d.PUBLIC");
        assertEquals("1|50 ;; 3|null", answer(engine, "SELECT * FROM kept ORDER BY id"));
        assertEquals("1|50 ;; 3|null", answer(engine, "SELECT * FROM lat ORDER BY id"));
        assertEquals("answered", answer(engine, "SELECT * FROM outcome"));
        assertEquals("1", answer(engine,
            "SELECT COUNT(*) FROM INFORMATION_SCHEMA.VIEWS WHERE TABLE_NAME = 'VW' AND TABLE_SCHEMA = 'PUBLIC'"));
        assertTrue(answer(engine, "SELECT * FROM vw ORDER BY id").startsWith(
            "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated"),
            answer(engine, "SELECT * FROM vw ORDER BY id"));
        assertEquals("1|50 ;; 3|null", answer(engine, "SELECT * FROM dt ORDER BY id"));
        engine.execute("INSERT INTO f VALUES (2)");
        assertTrue(answer(engine, "ALTER DYNAMIC TABLE dt REFRESH").contains(
            "Unsupported subquery type cannot be evaluated"), answer(engine, "ALTER DYNAMIC TABLE dt REFRESH"));
        assertEquals("1|50 ;; 3|null", answer(engine, "SELECT * FROM dt ORDER BY id"), "its rows stay");
    }

    @Test
    public void aSavedStateWrittenUnderAnyIsReadByARestrictedEngine() throws Exception {
        store(any);
        any.checkpointStateTo(dir.resolve("state"));
        final DatabaseEngine restored = new DatabaseEngine();
        try {
            restored.restoreStateFrom(dir.resolve("state"));
            assertStored(restored);
        } finally {
            restored.shutdown();
        }
    }

    @Test
    public void aLogWrittenUnderAnyReplaysAsItRan() throws Exception {
        final DatabaseEngine first = seeded(new DatabaseEngine(logged("any")));
        store(first);
        first.shutdown();
        final DatabaseEngine recovered = new DatabaseEngine(logged("restricted"));
        try {
            assertTrue(recovered.getWalReplayFailures().isEmpty(), String.valueOf(recovered.getWalReplayFailures()));
            assertStored(recovered);
        } finally {
            recovered.shutdown();
        }
    }

    @Test
    public void aLogWrittenUnderTheDefaultReplaysAsItRan() throws Exception {
        final DatabaseEngine first = seeded(new DatabaseEngine(logged("restricted")));
        first.execute("CREATE TABLE lat AS " + LATERAL);
        first.execute("CREATE TABLE outcome (o VARCHAR)");
        first.execute("""
            BEGIN
                SELECT id, (SELECT v FROM g WHERE g.id = f.id) AS x FROM f;
                INSERT INTO outcome VALUES ('answered');
            EXCEPTION
                WHEN OTHER THEN INSERT INTO outcome VALUES ('refused');
            END;
            """);
        first.shutdown();
        final DatabaseEngine recovered = new DatabaseEngine(logged("any"));
        try {
            assertTrue(recovered.getWalReplayFailures().isEmpty(), String.valueOf(recovered.getWalReplayFailures()));
            recovered.execute("USE SCHEMA d.PUBLIC");
            assertEquals("1|50", answer(recovered, "SELECT * FROM lat ORDER BY id"));
            assertEquals("refused", answer(recovered, "SELECT * FROM outcome"));
            assertEquals("1|50 ;; 3|null", answer(recovered, VALUE + " ORDER BY id"));
        } finally {
            recovered.shutdown();
        }
    }
}
