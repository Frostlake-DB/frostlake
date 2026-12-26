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
package dev.frostlake.executor;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which statements change one database alone by what they are written as: a CREATE or a DROP of a table, a view, a
 * stream, a procedure or a function that names no database but one.
 */
public class DatabaseLocalStatementsTest {

    private static boolean candidate(final String sql) {
        return DatabaseLocalStatements.candidate(
            QueryExecutor.parsedScriptQuietly(sql).flowChain().get(0).statement().get(0));
    }

    @Test
    public void objectsOfADatabaseAreCandidates() {
        assertTrue(candidate("CREATE VIEW v AS SELECT 1 x"));
        assertTrue(candidate("CREATE OR REPLACE SECURE VIEW s.v AS SELECT k FROM s.t"));
        assertTrue(candidate("CREATE TABLE t (k INT)"));
        assertTrue(candidate("CREATE OR REPLACE TRANSIENT TABLE t (k INT)"));
        assertTrue(candidate("CREATE TEMPORARY TABLE t2 LIKE t"));
        assertTrue(candidate("CREATE STREAM st ON TABLE t"));
        assertTrue(candidate("CREATE OR REPLACE PROCEDURE p() RETURNS INT LANGUAGE SQL AS 'BEGIN RETURN 1; END'"));
        assertTrue(candidate("CREATE FUNCTION f(x INT) RETURNS INT AS 'x + 1'"));
        assertTrue(candidate("DROP TABLE IF EXISTS t"));
        assertTrue(candidate("DROP VIEW v"));
        assertTrue(candidate("DROP PROCEDURE p()"));
        assertTrue(candidate("ALTER TABLE t ADD COLUMN c INT"));
        assertTrue(candidate("ALTER TABLE IF EXISTS t ALTER COLUMN c DROP NOT NULL"));
        assertTrue(candidate("ALTER TABLE t SWAP WITH u"));
        assertTrue(candidate("CREATE DATABASE d2"));
        assertTrue(candidate("CREATE TABLE t2 AS SELECT * FROM t"));
        assertTrue(candidate("CREATE OR REPLACE TEMPORARY TABLE t2 CLONE t"));
        assertTrue(candidate("CREATE OR REPLACE TRANSIENT DATABASE d2 CLONE d DATA_RETENTION_TIME_IN_DAYS = 0"));
        assertTrue(candidate("DROP DATABASE IF EXISTS d2"));
    }

    @Test
    public void everythingElseIsNot() {
        assertFalse(candidate("CREATE SCHEMA s2"));
        assertFalse(candidate("ALTER DATABASE d2 RENAME TO d3"));
        assertFalse(candidate("UNDROP DATABASE d2"));
        assertFalse(candidate("DROP SCHEMA s2"));
        assertFalse(candidate("CREATE TABLE t2 USING TEMPLATE (SELECT 1)"));
        assertFalse(candidate("CREATE MATERIALIZED VIEW mv AS SELECT k FROM t"));
        assertFalse(candidate("CREATE DYNAMIC TABLE dt TARGET_LAG = '1 minute' WAREHOUSE = w AS SELECT k FROM t"));
        assertFalse(candidate("CREATE ROLE r"));
        assertFalse(candidate("GRANT SELECT ON TABLE t TO ROLE r"));
        assertFalse(candidate("ALTER VIEW v RENAME TO w"));
        assertFalse(candidate("ALTER ICEBERG TABLE t REFRESH"));
        assertFalse(candidate("ALTER SCHEMA s RENAME TO s2"));
        assertFalse(candidate("INSERT INTO t VALUES (1)"));
        assertFalse(candidate("SELECT 1"));
    }

    @Test
    public void aStatementThatNamesOnlyItsDatabaseIsLocalToIt() {
        assertTrue(DatabaseLocalStatements.namesNoOtherDatabase("CREATE VIEW v AS SELECT k FROM t", "D"));
        assertTrue(DatabaseLocalStatements.namesNoOtherDatabase("CREATE VIEW s.v AS SELECT a.k FROM s.t a", "D"));
        assertTrue(DatabaseLocalStatements.namesNoOtherDatabase("CREATE VIEW d.s.v AS SELECT k FROM D.s.t", "D"));
        assertTrue(DatabaseLocalStatements.namesNoOtherDatabase("DROP TABLE \"my db\".s.t", "my db"));
        assertTrue(DatabaseLocalStatements.namesNoOtherDatabase("CREATE VIEW v AS SELECT k FROM d..t", "D"));
        assertTrue(DatabaseLocalStatements.namesNoOtherDatabase(
            "CREATE PROCEDURE p() RETURNS INT LANGUAGE SQL AS $$ BEGIN RETURN (SELECT COUNT(*) FROM other.s.t); END $$",
            "D"), "a routine's body is read when it is called");
    }

    @Test
    public void aStatementThatNamesAnotherDatabaseOrReadsANameIsNot() {
        assertFalse(DatabaseLocalStatements.namesNoOtherDatabase("CREATE VIEW v AS SELECT k FROM other.s.t", "D"));
        assertFalse(DatabaseLocalStatements.namesNoOtherDatabase("CREATE VIEW other.s.v AS SELECT 1 x", "D"));
        assertFalse(DatabaseLocalStatements.namesNoOtherDatabase("CREATE VIEW v AS SELECT k FROM other..t", "D"));
        assertFalse(DatabaseLocalStatements.namesNoOtherDatabase("DROP TABLE \"d\".s.t", "D"),
            "a quoted name is the database of exactly that spelling");
        assertFalse(DatabaseLocalStatements.namesNoOtherDatabase("DROP TABLE IDENTIFIER($name)", "D"));
        assertFalse(DatabaseLocalStatements.namesNoOtherDatabase("CREATE TABLE t2 LIKE IDENTIFIER('other.s.t')", "D"));
        assertFalse(DatabaseLocalStatements.namesNoOtherDatabase("CREATE VIEW v AS SELECT $1 FROM t", "D"));
    }
}
