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

package dev.frostlake.persistence;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Writes a data directory as a released version leaves it, for {@link ReleasedDirectoriesTest}. It uses only what every
 * release has, so that it is compiled and run against a release's jar, its geospatial pack and their dependencies,
 * once for each form: {@code java -Duser.home=/tmp/fl/home -Duser.name=fl -Duser.timezone=UTC … ReleasedDirectoryWriter log
 * /tmp/fl/data}, or {@code snapshot}. The directory, zipped, is the test's resource: paths and names of the machine
 * that writes it are not to be in it.
 */
public final class ReleasedDirectoryWriter {

    /** What stands in the snapshot or the checkpoint. */
    static final String[] BEFORE = {
        "CREATE DATABASE kept COMMENT = 'from a release'",
        "CREATE SCHEMA kept.s",
        "USE SCHEMA kept.s",
        "CREATE TABLE numbers (id INT PRIMARY KEY, n NUMBER(12, 2) DEFAULT 1.5, w NUMBER(38, 0), f FLOAT, d DECFLOAT)",
        "INSERT INTO numbers SELECT 1, 12.34, 99999999999999999999999999999999999999, 0.1::FLOAT, 1.25::DECFLOAT",
        "INSERT INTO numbers SELECT 2, -0.01, -7, 'NaN'::FLOAT, 1e100::DECFLOAT",
        "INSERT INTO numbers VALUES (3, NULL, NULL, NULL, NULL)",
        "CREATE TABLE texts (id INT, v VARCHAR, s VARCHAR(20) NOT NULL, c CHAR(3), b BINARY, u UUID)",
        "INSERT INTO texts SELECT 1, 'a \u017c\u00f3\u0142w \ud83d\ude00', 'short', 'abc', TO_BINARY('00FF', 'HEX'), "
            + "'6ba7b810-9dad-11d1-80b4-00c04fd430c8'::UUID",
        "INSERT INTO texts SELECT 2, '', '', NULL, NULL, NULL",
        "CREATE TABLE times (id INT, d DATE, t TIME, t3 TIME(3), n TIMESTAMP_NTZ, n3 TIMESTAMP_NTZ(3), "
            + "l TIMESTAMP_LTZ, z TIMESTAMP_TZ, b BOOLEAN)",
        "INSERT INTO times SELECT 1, '2024-02-29'::DATE, '12:34:56.789123456'::TIME, '01:02:03.004'::TIME(3), "
            + "'2024-02-29 01:02:03.123456789'::TIMESTAMP_NTZ, '1969-12-31 23:59:59.999'::TIMESTAMP_NTZ(3), "
            + "'2024-07-01 10:00:00 +00:00'::TIMESTAMP_LTZ, '2024-07-01 10:00:00 +05:30'::TIMESTAMP_TZ, TRUE",
        "INSERT INTO times SELECT 2, '0001-01-01'::DATE, NULL, NULL, NULL, NULL, NULL, NULL, FALSE",
        "CREATE TABLE spans (id INT, m INTERVAL YEAR TO MONTH, s INTERVAL DAY TO SECOND)",
        "INSERT INTO spans SELECT 1, INTERVAL '1-2' YEAR TO MONTH, INTERVAL '3 04:05:06.7' DAY TO SECOND",
        "CREATE TABLE documents (id INT, v VARIANT, o OBJECT, a ARRAY)",
        "INSERT INTO documents SELECT 1, PARSE_JSON('{\"a\": [1, 2.50, null, \"x\"], \"b\": {\"c\": true}}'), "
            + "OBJECT_CONSTRUCT('k', 1, 'd', '2024-01-02'::DATE), ARRAY_CONSTRUCT(1, 'two', 3.5, NULL)",
        "INSERT INTO documents SELECT 2, TO_VARIANT('2024-01-02'::DATE), NULL, ARRAY_CONSTRUCT()",
        "INSERT INTO documents SELECT 3, PARSE_JSON('null'), NULL, NULL",
        "CREATE TABLE shaped (id INT, a ARRAY(NUMBER(10, 0)), o OBJECT(x INT, y VARCHAR), m MAP(VARCHAR, INT))",
        "INSERT INTO shaped SELECT 1, [1, 2]::ARRAY(NUMBER(10, 0)), {'x': 1, 'y': 'z'}::OBJECT(x INT, y VARCHAR), "
            + "{'k': 5}::MAP(VARCHAR, INT)",
        "CREATE TABLE vectors (id INT, f VECTOR(FLOAT, 3), i VECTOR(INT, 2))",
        "INSERT INTO vectors SELECT 1, [1.5, -2, 0]::VECTOR(FLOAT, 3), [1, 2]::VECTOR(INT, 2)",
        "CREATE TABLE places (id INT, g GEOGRAPHY, m GEOMETRY)",
        "INSERT INTO places VALUES (1, NULL, NULL)",
        "INSERT INTO places SELECT 2, TO_GEOGRAPHY('POINT(1.5 -2)'), TO_GEOMETRY('LINESTRING(0 0, 3 4)')",
        "CREATE TABLE files (id INT, f FILE)",
        "INSERT INTO files VALUES (1, NULL)",
        "CREATE TABLE changed (id INT AUTOINCREMENT, a VARCHAR, n INT)",
        "INSERT INTO changed (a, n) SELECT 'row ' || SEQ4(), SEQ4() FROM TABLE(GENERATOR(ROWCOUNT => 20))",
        "CREATE STREAM changes ON TABLE changed",
        "UPDATE changed SET n = n + 100 WHERE n < 2",
        "DELETE FROM changed WHERE n = 5",
        "CREATE VIEW small AS SELECT id, a FROM changed WHERE n < 10",
        "CREATE MATERIALIZED VIEW summed AS SELECT COUNT(*) AS c, SUM(n) AS t FROM changed",
        "CREATE SEQUENCE counter START = 10 INCREMENT = 5",
        "CREATE TABLE drawn AS SELECT counter.NEXTVAL AS v",
        "CREATE FILE FORMAT bars TYPE = CSV FIELD_DELIMITER = '|'",
        "CREATE STAGE loads FILE_FORMAT = (FORMAT_NAME = 'bars')",
        "COPY INTO @loads/seven.csv FROM (SELECT 7) FILE_FORMAT = (TYPE = CSV COMPRESSION = NONE) SINGLE = TRUE",
        "CREATE TABLE loaded (v INT)",
        "COPY INTO loaded FROM @loads FILES = ('seven.csv')",
        "CREATE TASK hourly SCHEDULE = '60 MINUTE' AS INSERT INTO drawn SELECT 0",
        "CREATE TASK after_it AFTER hourly AS SELECT 1",
        "CREATE FUNCTION twice(x INT) RETURNS INT AS 'x * 2'",
        "CREATE FUNCTION joined(x VARCHAR) RETURNS VARCHAR LANGUAGE JAVA IMMUTABLE HANDLER = 'J.join' AS "
            + "'class J { public static String join(String x) { return x + x; } }'",
        "CREATE FUNCTION pairs(x INT) RETURNS TABLE (a INT, b VARCHAR) AS 'SELECT id, a FROM changed WHERE id < 3'",
        "CREATE PROCEDURE added(x INT) RETURNS INT LANGUAGE SQL AS "
            + "'BEGIN INSERT INTO drawn VALUES (:x); RETURN x; END'",
        "CREATE MASKING POLICY hidden AS (v VARCHAR) RETURNS VARCHAR -> CASE WHEN CURRENT_ROLE() = 'NONE' THEN v "
            + "ELSE '***' END",
        "CREATE TABLE masked (v VARCHAR WITH MASKING POLICY hidden)",
        "INSERT INTO masked VALUES ('secret')",
        "CREATE TAG kind ALLOWED_VALUES 'a', 'b'",
        "ALTER TABLE changed SET TAG kind = 'a'",
        "CREATE TABLE gone AS SELECT * FROM numbers",
        "DROP TABLE gone",
        "CREATE TABLE copied CLONE changed",
        "CREATE WAREHOUSE wh",
        "CREATE DYNAMIC TABLE followed TARGET_LAG = '1 day' WAREHOUSE = wh AS SELECT id, n FROM changed WHERE n > 10",
        "CREATE ROLE reader",
        "GRANT USAGE ON DATABASE kept TO ROLE reader",
        "GRANT SELECT ON TABLE changed TO ROLE reader",
        "CREATE USER guest DEFAULT_ROLE = reader",
        "CREATE ALERT watch SCHEDULE = '60 MINUTE' IF (EXISTS (SELECT 1 FROM changed)) THEN INSERT INTO drawn SELECT 0",
        "CREATE TABLE \"odd Name\" (\"a b\" INT)",
        "INSERT INTO \"odd Name\" VALUES (1)",
    };

    /** What only the log holds, where there is one. */
    static final String[] AFTER = {
        "INSERT INTO kept.s.numbers SELECT 4, 5.55, 5, 2.5::FLOAT, 0.5::DECFLOAT",
        "INSERT INTO kept.s.documents SELECT 4, PARSE_JSON('[1.0, 1e3]'), OBJECT_CONSTRUCT('later', TRUE), NULL",
        "UPDATE kept.s.changed SET a = 'later' WHERE id = 20",
        "CREATE TABLE kept.s.late (n NUMBER(5, 1), v VARIANT)",
        "INSERT INTO kept.s.late SELECT 1.5, 2::VARIANT",
    };

    private ReleasedDirectoryWriter() {
    }

    /**
     * Writes one.
     *
     * @param arguments the form, {@code log} or {@code snapshot}, and the directory
     * @throws Exception when it cannot
     */
    public static void main(final String[] arguments) throws Exception {
        final boolean log = arguments[0].equals("log");
        final Path directory = Paths.get(arguments[1]);
        Files.createDirectories(directory.resolve("stages"));
        final EngineConfig config = new EngineConfig();
        if (log) {
            config.setProperty("durability.walEnabled", "true");
            config.setProperty("durability.walFile", directory.resolve("wal.log").toString());
        } else {
            config.setProperty("persistence.enabled", "true");
            config.setProperty("persistence.directory", directory.toString());
            config.setProperty("persistence.autoSave", "false");
        }
        final DatabaseEngine engine = new DatabaseEngine(config);
        final StringBuilder refused = new StringBuilder();
        run(engine, BEFORE, refused);
        if (log) {
            final Method checkpoint = DatabaseEngine.class.getDeclaredMethod("checkpoint");
            checkpoint.setAccessible(true);
            checkpoint.invoke(engine);
        }
        run(engine, AFTER, refused);
        Files.write(directory.resolveSibling("refused-" + arguments[0]),
            refused.toString().getBytes(StandardCharsets.UTF_8));
        if (!log) {
            engine.shutdown();
        }
        // As a crash leaves the log: its last statements stand in no checkpoint.
        Runtime.getRuntime().halt(0);
    }

    private static void run(final DatabaseEngine engine, final String[] statements, final StringBuilder refused) {
        for (final String statement : statements) {
            try {
                engine.execute(statement);
            } catch (final RuntimeException refusal) {
                refused.append(statement).append('\n').append("    ").append(refusal.getMessage()).append('\n');
            }
        }
    }
}
