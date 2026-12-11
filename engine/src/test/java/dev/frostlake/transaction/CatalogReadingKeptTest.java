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

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.executor.ReadOnlyBodies;
import dev.frostlake.http.SessionContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the engine's requests have read of its catalog is kept while a procedure's statements run alone over rows
 * ({@code concurrency.parallelWrites}): a statement that stores or reads rows changes no object, so the next
 * statement is judged by the same reading. A statement that changes the catalog has the catalog read again, and what it made is seen by the
 * statements after it; a session's own temporary table has only the tables read again.
 */
public class CatalogReadingKeptTest {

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
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private long number(final String sql) {
        return ((Number) engine.executeQuery(sql, session).getRows().get(0).getValues().get(0)).longValue();
    }

    @Test
    public void statementsThatRunAloneOverRowsShareOneReading() {
        // A table named by a variable is known only as the statement runs, so each INSERT runs alone.
        engine.execute("""
            CREATE PROCEDURE fill(n INT) RETURNS INT LANGUAGE SQL AS
            $$
            DECLARE
              t VARCHAR DEFAULT 'q';
            BEGIN
              FOR i IN 1 TO n DO
                INSERT INTO IDENTIFIER(:t) VALUES (:i);
              END FOR;
              RETURN (SELECT COUNT(*) FROM q);
            END
            $$""", session);
        assertEquals(3L, number("CALL fill(3)"));
        final long before = ReadOnlyBodies.readCount();

        assertEquals(43L, number("CALL fill(40)"));

        final long read = ReadOnlyBodies.readCount() - before;
        assertTrue(read <= 5, "the catalog was read through " + read + " times for 40 statements over rows");
    }

    @Test
    public void aStatementThatChangesTheCatalogIsSeenByTheNextOne() {
        engine.execute("CREATE SEQUENCE s", session);
        // The function made by the block's second statement moves a sequence, which a query may not do beside
        // other sessions: the third statement is judged by a reading that holds it, and the sequence moves once.
        engine.execute("""
            CREATE PROCEDURE grow() RETURNS INT LANGUAGE SQL AS
            $$
            DECLARE
              t VARCHAR DEFAULT 'q';
              v INT;
            BEGIN
              INSERT INTO IDENTIFIER(:t) VALUES (1);
              CREATE OR REPLACE FUNCTION nextk() RETURNS NUMBER AS 'SELECT s.NEXTVAL';
              INSERT INTO IDENTIFIER(:t) VALUES (2);
              SELECT nextk() INTO :v;
              RETURN v;
            END
            $$""", session);
        final long before = ReadOnlyBodies.readCount();

        assertEquals(1L, number("CALL grow()"));

        assertTrue(ReadOnlyBodies.readCount() > before, "the catalog was read again after it changed");
        assertEquals(2L, number("SELECT COUNT(*) FROM q"));
        assertEquals(2L, number("SELECT nextk()"));
    }

    @Test
    public void aSessionsOwnTemporaryTablesLeaveTheRestOfTheReading() {
        // Each turn makes a temporary table of plain columns, fills it and drops it: only the tables read move.
        engine.execute("""
            CREATE PROCEDURE scratch(n INT) RETURNS INT LANGUAGE SQL AS
            $$
            DECLARE
              total INT DEFAULT 0;
              got INT;
            BEGIN
              FOR i IN 1 TO n DO
                CREATE OR REPLACE TEMPORARY TABLE mine (k INT);
                INSERT INTO mine VALUES (:i), (:i);
                SELECT SUM(k) INTO :got FROM mine;
                total := total + got;
                DROP TABLE mine;
              END FOR;
              RETURN total;
            END
            $$""", session);
        assertEquals(6L, number("CALL scratch(2)"));
        final long before = ReadOnlyBodies.readCount();

        assertEquals(930L, number("CALL scratch(30)"));

        final long read = ReadOnlyBodies.readCount() - before;
        assertTrue(read <= 5, "the catalog was read through " + read + " times for 30 temporary tables");
    }
}
