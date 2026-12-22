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

package dev.frostlake.ddl;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * Every DROP takes a trailing CASCADE or RESTRICT — a table, a view, a sequence, a function, a user and the rest,
 * with IF EXISTS too — while writing both is a syntax error at the second, and a missing object is still refused
 * by name. Every cell is live-verified.
 */
public class DropBehaviorTest extends BaseDatabaseTest {

    /** The first row's first cell, "no row", or the refusal on one line. */
    private String answer(final String sql) {
        try {
            for (final Row row : engine.executeQuery(sql).getRows()) {
                return String.valueOf(row.getValue(0));
            }
            return "no row";
        } catch (final RuntimeException refused) {
            return String.valueOf(refused.getMessage()).replace('\n', '|');
        }
    }

    @Test
    public void everyDropTakesADropBehavior() {
        engine.execute("CREATE TABLE c1 (a INT)");
        engine.execute("CREATE TABLE c2 (a INT)");
        engine.execute("CREATE VIEW cv AS SELECT a FROM c1");
        engine.execute("CREATE TABLE c3 (a INT)");
        engine.execute("CREATE VIEW cv2 AS SELECT 1 AS x");
        engine.execute("CREATE SEQUENCE sq1");
        assertEquals("CV successfully dropped.", answer("DROP VIEW cv CASCADE"));
        assertEquals("C1 successfully dropped.", answer("DROP TABLE c1 CASCADE"));
        assertEquals("C2 successfully dropped.", answer("DROP TABLE c2 RESTRICT"));
        assertEquals("Drop statement executed successfully (NOTHING_HERE already dropped).",
            answer("DROP TABLE IF EXISTS nothing_here CASCADE"));
        assertEquals("CV2 successfully dropped.", answer("DROP VIEW cv2 RESTRICT"));
        assertEquals("C3 successfully dropped.", answer("DROP TABLE IF EXISTS c3 RESTRICT"));
        assertEquals("SQ1 successfully dropped.", answer("DROP SEQUENCE sq1 CASCADE"));
        assertEquals("Drop statement executed successfully (X2 already dropped).",
            answer("DROP TABLE IF EXISTS x2 cascade"));
        final String[] ifExists = {
            "DROP MATERIALIZED VIEW IF EXISTS mv1 CASCADE", "DROP STREAM IF EXISTS st1 CASCADE",
            "DROP FUNCTION IF EXISTS f1() CASCADE", "DROP TASK IF EXISTS tk1 CASCADE", "DROP STAGE IF EXISTS stg1 CASCADE",
            "DROP FILE FORMAT IF EXISTS ff1 CASCADE", "DROP DYNAMIC TABLE IF EXISTS dt1 CASCADE", "DROP TAG IF EXISTS tg1 CASCADE",
            "DROP PROCEDURE IF EXISTS p1() CASCADE", "DROP PIPE IF EXISTS pp1 CASCADE",
            "DROP WAREHOUSE IF EXISTS drop_behavior_wh CASCADE", "DROP ROLE IF EXISTS drop_behavior_role CASCADE",
            "DROP USER IF EXISTS drop_behavior_user CASCADE", "DROP MASKING POLICY IF EXISTS mp1 CASCADE",
            "DROP ROW ACCESS POLICY IF EXISTS rap1 CASCADE", "DROP CORTEX SEARCH SERVICE IF EXISTS css1 CASCADE",
            "DROP CONTACT IF EXISTS ct1 CASCADE", "DROP SCHEMA IF EXISTS nosch CASCADE",
            "DROP DATABASE IF EXISTS drop_behavior_nodb RESTRICT",
        };
        for (final String drop : ifExists) {
            final String told = answer(drop);
            assertTrue(told.startsWith("Drop statement executed successfully (") && told.endsWith(" already dropped)."),
                drop + " => " + told);
        }
        assertEquals("0", answer("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'TEST_SCHEMA'"));
        assertEquals("0", answer("SELECT COUNT(*) FROM information_schema.sequences"));
    }

    /** How many rows a listing answers. */
    private int listed(final String sql) {
        return engine.executeQuery(sql).getRows().size();
    }

    /**
     * The kinds whose DROP the documentation writes with CASCADE | RESTRICT - a table, an external table, an Iceberg
     * table, a sequence, a schema and a database - each dropped under either word while it is there, and gone after.
     */
    @Test
    public void anExistingObjectOfEachDocumentedKindIsDroppedUnderEitherWord() {
        assumeFalse(isLiveSnowflake(), "an external table and an Iceberg table need storage the account has not");
        for (final String sql : new String[] {
            "CREATE TABLE k1 (a INT)", "CREATE TABLE k2 (a INT)", "CREATE SEQUENCE ks1", "CREATE SEQUENCE ks2",
            "CREATE STAGE kes URL = 's3://drop-behavior/path/'",
            "CREATE EXTERNAL TABLE ke1 (a INT AS (value:a::INT)) LOCATION = @kes FILE_FORMAT = (TYPE = JSON)"
                + " AUTO_REFRESH = FALSE",
            "CREATE EXTERNAL TABLE ke2 (a INT AS (value:a::INT)) LOCATION = @kes FILE_FORMAT = (TYPE = JSON)"
                + " AUTO_REFRESH = FALSE",
            "CREATE EXTERNAL VOLUME drop_behavior_ev STORAGE_LOCATIONS = ((NAME = 'l' STORAGE_PROVIDER = 'S3'"
                + " STORAGE_BASE_URL = 's3://drop-behavior/' STORAGE_AWS_ROLE_ARN = 'arn:aws:iam::1:role/r'))",
            "CREATE ICEBERG TABLE ki1 (a INT) CATALOG = 'SNOWFLAKE' BASE_LOCATION = 'x'"
                + " EXTERNAL_VOLUME = 'drop_behavior_ev'",
            "CREATE ICEBERG TABLE ki2 (a INT) CATALOG = 'SNOWFLAKE' BASE_LOCATION = 'x'"
                + " EXTERNAL_VOLUME = 'drop_behavior_ev'",
        }) {
            engine.execute(sql);
        }
        try {
            assertEquals("K1 successfully dropped.", answer("DROP TABLE k1 CASCADE"));
            assertEquals("K2 successfully dropped.", answer("DROP TABLE k2 RESTRICT"));
            assertEquals("KS1 successfully dropped.", answer("DROP SEQUENCE ks1 CASCADE"));
            assertEquals("KS2 successfully dropped.", answer("DROP SEQUENCE ks2 RESTRICT"));
            assertEquals("KE1 successfully dropped.", answer("DROP EXTERNAL TABLE ke1 CASCADE"));
            assertEquals("KE2 successfully dropped.", answer("DROP EXTERNAL TABLE ke2 RESTRICT"));
            assertEquals("KI1 successfully dropped.", answer("DROP ICEBERG TABLE ki1 CASCADE"));
            assertEquals("KI2 successfully dropped.", answer("DROP ICEBERG TABLE ki2 RESTRICT"));
            assertEquals(0, listed("SHOW TABLES LIKE 'K%'"));
            assertEquals(0, listed("SHOW SEQUENCES LIKE 'KS%'"));
            assertEquals(0, listed("SHOW EXTERNAL TABLES LIKE 'KE%'"));
            assertEquals(0, listed("SHOW ICEBERG TABLES LIKE 'KI%'"));
        } finally {
            engine.execute("DROP EXTERNAL VOLUME IF EXISTS drop_behavior_ev");
        }
    }

    @Test
    public void anExistingSchemaAndDatabaseAreDroppedUnderEitherWord() {
        assumeFalse(isLiveSnowflake(), "databases outside the test's own are not made on the account");
        for (final String sql : new String[] {
            "CREATE SCHEMA test_db.drop_behavior_s1", "CREATE TABLE test_db.drop_behavior_s1.t (a INT)",
            "CREATE SCHEMA test_db.drop_behavior_s2", "CREATE TABLE test_db.drop_behavior_s2.t (a INT)",
            "CREATE DATABASE drop_behavior_d1", "CREATE TABLE drop_behavior_d1.public.t (a INT)",
            "CREATE DATABASE drop_behavior_d2", "CREATE TABLE drop_behavior_d2.public.t (a INT)",
            "USE SCHEMA test_db.test_schema",
        }) {
            engine.execute(sql);
        }
        assertEquals("DROP_BEHAVIOR_S1 successfully dropped.", answer("DROP SCHEMA test_db.drop_behavior_s1 CASCADE"));
        assertEquals("DROP_BEHAVIOR_S2 successfully dropped.", answer("DROP SCHEMA test_db.drop_behavior_s2 RESTRICT"));
        assertEquals("DROP_BEHAVIOR_D1 successfully dropped.", answer("DROP DATABASE drop_behavior_d1 CASCADE"));
        assertEquals("DROP_BEHAVIOR_D2 successfully dropped.", answer("DROP DATABASE drop_behavior_d2 RESTRICT"));
        assertEquals(0, listed("SHOW SCHEMAS LIKE 'DROP_BEHAVIOR_S%' IN DATABASE test_db"));
        assertEquals(0, listed("SHOW DATABASES LIKE 'DROP_BEHAVIOR_D%'"));
    }

    /**
     * RESTRICT keeps a table, a schema or a database another table's foreign key still reads, and CASCADE drops it
     * (documented).
     */
    @Test
    public void restrictKeepsWhatAForeignKeyReadsAndCascadeDropsIt() {
        assumeFalse(isLiveSnowflake(), "databases outside the test's own are not made on the account");
        for (final String sql : new String[] {
            "CREATE TABLE kp (id INT PRIMARY KEY)", "CREATE TABLE kc (id INT REFERENCES kp (id))",
            "CREATE SCHEMA test_db.drop_behavior_s3", "CREATE TABLE test_db.drop_behavior_s3.p (id INT PRIMARY KEY)",
            "CREATE TABLE test_db.test_schema.kc2 (id INT REFERENCES test_db.drop_behavior_s3.p (id))",
            "CREATE DATABASE drop_behavior_d3", "CREATE TABLE drop_behavior_d3.public.p (id INT PRIMARY KEY)",
            "CREATE TABLE test_db.test_schema.kc3 (id INT REFERENCES drop_behavior_d3.public.p (id))",
            "USE SCHEMA test_db.test_schema",
        }) {
            engine.execute(sql);
        }
        assertEquals("SQL compilation error:|Cannot drop the table because of dependencies",
            answer("DROP TABLE kp RESTRICT"));
        assertEquals("SQL compilation error:|Cannot drop the schema because of dependencies",
            answer("DROP SCHEMA test_db.drop_behavior_s3 RESTRICT"));
        assertEquals("SQL compilation error:|Cannot drop the database because of dependencies",
            answer("DROP DATABASE drop_behavior_d3 RESTRICT"));
        assertEquals(1, listed("SHOW TABLES LIKE 'KP'"));
        assertEquals(1, listed("SHOW SCHEMAS LIKE 'DROP_BEHAVIOR_S3' IN DATABASE test_db"));
        assertEquals(1, listed("SHOW DATABASES LIKE 'DROP_BEHAVIOR_D3'"));
        assertEquals("KP successfully dropped.", answer("DROP TABLE kp CASCADE"));
        assertEquals("DROP_BEHAVIOR_S3 successfully dropped.", answer("DROP SCHEMA test_db.drop_behavior_s3 CASCADE"));
        assertEquals("DROP_BEHAVIOR_D3 successfully dropped.", answer("DROP DATABASE drop_behavior_d3 CASCADE"));
        assertEquals(0, listed("SHOW TABLES LIKE 'KP'"));
        assertEquals(0, listed("SHOW SCHEMAS LIKE 'DROP_BEHAVIOR_S3' IN DATABASE test_db"));
        assertEquals(0, listed("SHOW DATABASES LIKE 'DROP_BEHAVIOR_D3'"));
    }

    @Test
    public void bothBehaviorsOrAMissingObjectAreRefused() {
        engine.execute("CREATE TABLE c4 (a INT)");
        assertEquals("SQL compilation error:|syntax error line 1 at position 22 unexpected 'RESTRICT'.",
            answer("DROP TABLE c4 CASCADE RESTRICT"));
        assertEquals("SQL compilation error:|syntax error line 1 at position 32 unexpected 'CASCADE'.",
            answer("DROP VIEW IF EXISTS x3 RESTRICT CASCADE"));
        assertEquals(hinted("SQL compilation error:|Table 'TEST_DB.TEST_SCHEMA.NOTHING2' does not exist or not authorized."),
            answer("DROP TABLE nothing2 CASCADE"));
    }
}
