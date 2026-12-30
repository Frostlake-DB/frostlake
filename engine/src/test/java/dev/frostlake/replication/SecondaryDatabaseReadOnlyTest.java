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

import static dev.frostlake.replication.ReplicationAccounts.answer;
import static dev.frostlake.replication.ReplicationAccounts.assertEngineAnswer;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import dev.frostlake.DatabaseEngine;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A secondary database is read-only: whatever would make, change or drop an object in it, or write the rows of one
 * of its tables, is refused, by every kind of statement and however the object is named; reading it, granting on
 * it, and the statements that are the secondary database's own go on.
 *
 * <p>The database under test is filled as an ordinary one and then made a secondary, as a refresh leaves one. That
 * a secondary database is read-only is documented; the sentence of the refusal and which of the database's own
 * statements run are the engine's.
 */
public class SecondaryDatabaseReadOnlyTest {

    private static final String READ_ONLY = "REFUSED Database 'REP' is read-only";

    /** Statements that would change the secondary database REP, named in full from another database. */
    private static final String[] CHANGES = {
        // schemas
        "CREATE SCHEMA rep.s2", "CREATE OR REPLACE SCHEMA rep.s", "CREATE SCHEMA IF NOT EXISTS rep.s",
        "CREATE TRANSIENT SCHEMA rep.s2", "CREATE SCHEMA rep.s3 CLONE loc.s", "DROP SCHEMA rep.s",
        "DROP SCHEMA IF EXISTS rep.nosuch", "UNDROP SCHEMA rep.gone", "ALTER SCHEMA rep.s RENAME TO rep.s9",
        "ALTER SCHEMA rep.s RENAME TO loc.s9", "ALTER SCHEMA loc.s RENAME TO rep.moved",
        "ALTER SCHEMA rep.s SET COMMENT = 'c'", "ALTER SCHEMA rep.s SET DATA_RETENTION_TIME_IN_DAYS = 2",
        "ALTER SCHEMA rep.s SWAP WITH loc.s", "ALTER SCHEMA loc.s SWAP WITH rep.s", "COMMENT ON SCHEMA rep.s IS 'c'",
        "ALTER SCHEMA rep.s ENABLE MANAGED ACCESS",
        // tables
        "CREATE TABLE rep.s.n (a INT)", "CREATE TEMPORARY TABLE rep.s.n (a INT)",
        "CREATE TRANSIENT TABLE rep.s.n (a INT)", "CREATE TABLE rep.s.n AS SELECT 1 a",
        "CREATE TABLE rep.s.n LIKE loc.s.t2", "CREATE TABLE rep.s.n CLONE loc.s.t2",
        "CREATE OR REPLACE TABLE rep.s.t (a INT)", "CREATE TABLE IF NOT EXISTS rep.s.t (a INT)",
        "DROP TABLE rep.s.t", "DROP TABLE IF EXISTS rep.s.nosuch", "UNDROP TABLE rep.s.t",
        "TRUNCATE TABLE rep.s.t", "TRUNCATE rep.s.t", "TRUNCATE TABLE IF EXISTS rep.s.t",
        "ALTER TABLE rep.s.t ADD COLUMN c INT", "ALTER TABLE rep.s.t DROP COLUMN b",
        "ALTER TABLE rep.s.t RENAME COLUMN b TO c", "ALTER TABLE rep.s.t RENAME TO rep.s.t9",
        "ALTER TABLE rep.s.t RENAME TO loc.s.t9", "ALTER TABLE loc.s.t2 RENAME TO rep.s.t2",
        "ALTER TABLE loc.s.t2 SWAP WITH rep.s.t", "ALTER TABLE rep.s.t SWAP WITH loc.s.t2",
        "ALTER TABLE rep.s.t SET COMMENT = 'c'", "ALTER TABLE rep.s.t SET TAG rep.s.tg = 'v'",
        "ALTER TABLE rep.s.t CLUSTER BY (a)", "ALTER TABLE IF EXISTS rep.s.t SET DATA_RETENTION_TIME_IN_DAYS = 0",
        "ALTER TABLE IDENTIFIER('rep.s.t') ADD COLUMN c INT",
        "COMMENT ON TABLE rep.s.t IS 'c'", "COMMENT ON COLUMN rep.s.t.a IS 'c'",
        // rows
        "INSERT INTO rep.s.t VALUES (2, 'y')", "INSERT INTO rep.s.t (a) VALUES (2)",
        "INSERT INTO rep.s.t SELECT a, b FROM loc.s.t2", "INSERT OVERWRITE INTO rep.s.t VALUES (2, 'y')",
        "INSERT INTO IDENTIFIER('rep.s.t') VALUES (3, 'i')",
        "INSERT ALL INTO loc.s.t2 INTO rep.s.t SELECT 1, 'z'",
        "INSERT FIRST WHEN 1 = 1 THEN INTO loc.s.t2 ELSE INTO rep.s.t SELECT 1, 'z'",
        "UPDATE rep.s.t SET b = 'u'", "UPDATE rep.s.t SET b = s.b FROM loc.s.t2 s WHERE rep.s.t.a = s.a",
        "DELETE FROM rep.s.t", "DELETE FROM rep.s.t USING loc.s.t2 s WHERE rep.s.t.a = s.a",
        "MERGE INTO rep.s.t USING loc.s.t2 s ON t.a = s.a WHEN MATCHED THEN UPDATE SET b = s.b",
        "COPY INTO rep.s.t FROM @loc.s.%t2",
        // sequences
        "CREATE SEQUENCE rep.s.sq2", "DROP SEQUENCE rep.s.sq", "ALTER SEQUENCE rep.s.sq SET INCREMENT = 2",
        "SELECT rep.s.sq.NEXTVAL", "SELECT * FROM TABLE(GETNEXTVAL(rep.s.sq))",
        // views
        "CREATE VIEW rep.s.v2 AS SELECT 1 a", "CREATE OR REPLACE VIEW rep.s.v AS SELECT 1 a",
        "CREATE SECURE VIEW rep.s.v2 AS SELECT 1 a", "DROP VIEW rep.s.v", "ALTER VIEW rep.s.v SET COMMENT = 'c'",
        "ALTER VIEW rep.s.v RENAME TO rep.s.v9", "COMMENT ON VIEW rep.s.v IS 'c'",
        "CREATE MATERIALIZED VIEW rep.s.mv AS SELECT a FROM rep.s.t",
        "CREATE DYNAMIC TABLE rep.s.dt TARGET_LAG = '1 minute' WAREHOUSE = w0 AS SELECT a FROM loc.s.t2",
        // routines
        "CREATE FUNCTION rep.s.f2(x INT) RETURNS INT AS 'x'", "CREATE OR REPLACE FUNCTION rep.s.f(x INT) RETURNS INT AS 'x'",
        "DROP FUNCTION rep.s.f(INT)", "ALTER FUNCTION rep.s.f(INT) SET COMMENT = 'c'",
        "ALTER FUNCTION rep.s.f(INT) RENAME TO rep.s.f9", "COMMENT ON FUNCTION rep.s.f(INT) IS 'c'",
        "CREATE PROCEDURE rep.s.p3() RETURNS INT LANGUAGE SQL AS 'BEGIN RETURN 1; END'", "DROP PROCEDURE rep.s.p()",
        "ALTER PROCEDURE rep.s.p() SET COMMENT = 'c'",
        // streams, tasks, alerts, pipes
        "CREATE STREAM rep.s.st2 ON TABLE rep.s.t", "CREATE STREAM rep.s.st2 ON TABLE loc.s.t2",
        "DROP STREAM rep.s.st", "ALTER STREAM rep.s.st SET COMMENT = 'c'",
        "CREATE TASK rep.s.tk2 SCHEDULE = '60 MINUTE' AS SELECT 1", "DROP TASK rep.s.tk", "ALTER TASK rep.s.tk RESUME",
        "ALTER TASK rep.s.tk SUSPEND", "ALTER TASK rep.s.tk SET SCHEDULE = '5 MINUTE'", "EXECUTE TASK rep.s.tk",
        "CREATE ALERT rep.s.al WAREHOUSE = w0 SCHEDULE = '1 MINUTE' IF (EXISTS (SELECT 1)) THEN SELECT 1",
        "CREATE PIPE rep.s.pi AS COPY INTO loc.s.t2 FROM @loc.s.%t2",
        // stages and file formats
        "CREATE STAGE rep.s.sg", "CREATE TEMPORARY STAGE rep.s.sg", "DROP STAGE rep.s.sg",
        "ALTER STAGE rep.s.sg SET COMMENT = 'c'", "CREATE FILE FORMAT rep.s.ff2 TYPE = CSV", "DROP FILE FORMAT rep.s.ff",
        "ALTER FILE FORMAT rep.s.ff SET COMMENT = 'c'",
        // tags and policies
        "CREATE TAG rep.s.tg2", "DROP TAG rep.s.tg", "ALTER TAG rep.s.tg SET COMMENT = 'c'", "UNDROP TAG rep.s.tg",
        "CREATE MASKING POLICY rep.s.mp2 AS (v VARCHAR) RETURNS VARCHAR -> v", "DROP MASKING POLICY rep.s.mp",
        "ALTER MASKING POLICY rep.s.mp SET COMMENT = 'c'",
        "CREATE ROW ACCESS POLICY rep.s.rap AS (a INT) RETURNS BOOLEAN -> TRUE",
        "CREATE SESSION POLICY rep.s.sp", "CREATE PASSWORD POLICY rep.s.pp", "CREATE AUTHENTICATION POLICY rep.s.ap",
        "CREATE NETWORK RULE rep.s.nr TYPE = IPV4 MODE = INGRESS VALUE_LIST = ('1.2.3.4')",
        "CREATE SECRET rep.s.sec TYPE = GENERIC_STRING SECRET_STRING = 'x'",
        // database roles
        "CREATE DATABASE ROLE rep.dr2", "DROP DATABASE ROLE rep.dr", "ALTER DATABASE ROLE rep.dr SET COMMENT = 'c'",
        // the other kinds a schema holds
        "CREATE EXTERNAL TABLE rep.s.et LOCATION = @loc.s.xs FILE_FORMAT = (TYPE = CSV)", "CREATE EVENT TABLE rep.s.ev",
        "CREATE NOTEBOOK rep.s.nb", "CREATE STREAMLIT rep.s.sl", "CREATE CONTACT rep.s.ct",
        "CREATE CORTEX SEARCH SERVICE rep.s.cs ON b WAREHOUSE = w0 TARGET_LAG = '1 hour' AS SELECT b FROM loc.s.t2",
        "CREATE SEMANTIC VIEW rep.s.sv TABLES (loc.s.t2)", "CREATE IMAGE REPOSITORY rep.s.ir",
        "CREATE GIT REPOSITORY rep.s.gr ORIGIN = 'https://e.x/r.git' API_INTEGRATION = ai",
        "DROP SESSION POLICY rep.s.sp", "DROP AUTHENTICATION POLICY rep.s.ap", "DROP SEMANTIC VIEW rep.s.sv",
        "DROP GIT REPOSITORY rep.s.gr", "DROP EXTERNAL TABLE rep.s.et", "DROP MODEL rep.s.m", "DROP ALERT rep.s.al",
        "DROP SECRET rep.s.sec", "DROP NETWORK RULE rep.s.nr", "DROP NOTEBOOK rep.s.nb", "DROP STREAMLIT rep.s.sl",
        "DROP PIPE rep.s.pi", "DROP MATERIALIZED VIEW rep.s.mv", "DROP DYNAMIC TABLE rep.s.dt",
        "DROP ROW ACCESS POLICY rep.s.rap", "DROP IMAGE REPOSITORY rep.s.ir", "DROP CONTACT rep.s.ct",
        "DROP CORTEX SEARCH SERVICE rep.s.cs", "ALTER MODEL rep.s.m SET COMMENT = 'c'",
        "ALTER SESSION POLICY rep.s.sp SET COMMENT = 'c'", "ALTER SECRET rep.s.sec SET COMMENT = 'c'",
        "ALTER NETWORK RULE rep.s.nr SET COMMENT = 'c'", "ALTER PIPE rep.s.pi SET COMMENT = 'c'",
        "ALTER ALERT rep.s.al SUSPEND", "ALTER DYNAMIC TABLE rep.s.dt REFRESH",
        "ALTER MATERIALIZED VIEW rep.s.mv SUSPEND", "COMMENT ON SEQUENCE rep.s.sq IS 'c'",
        "COMMENT ON STREAM rep.s.st IS 'c'", "COMMENT ON TASK rep.s.tk IS 'c'",
        // the database itself, where the change is its primary's to make
        "ALTER DATABASE rep SET TAG loc.s.tg0 = 'v'", "ALTER DATABASE rep UNSET TAG loc.s.tg0",
        "ALTER DATABASE rep SWAP WITH loc", "ALTER DATABASE loc SWAP WITH rep", "ALTER DATABASE rep UNSET READ_ONLY",
        // from another database: a stream made on one of its tables, and a write that consumes one of its streams
        "CREATE STREAM loc.s.on_rep ON TABLE rep.s.t", "CREATE STREAM loc.s.on_rep ON VIEW rep.s.v",
        "INSERT INTO loc.s.t2 SELECT a, b FROM rep.s.st", "CREATE TABLE loc.s.from_stream AS SELECT a FROM rep.s.st",
        // through a statement that runs statements
        "EXECUTE IMMEDIATE 'INSERT INTO rep.s.t VALUES (5, ''e'')'",
    };

    /** Statements that would change REP, written without its name by a session that stands in it. */
    private static final String[] CHANGES_IN_CURRENT_DATABASE = {
        "CREATE TABLE n (a INT)", "CREATE TEMPORARY TABLE n (a INT)", "CREATE TABLE s.n (a INT)",
        "CREATE OR REPLACE VIEW v AS SELECT 1 a", "CREATE SCHEMA s5", "DROP SCHEMA s", "CREATE DATABASE ROLE dr5",
        "INSERT INTO t VALUES (7, 'c')", "INSERT INTO s.t VALUES (7, 'c')", "UPDATE t SET b = 'q'", "DELETE FROM t",
        "MERGE INTO t USING loc.s.t2 s ON t.a = s.a WHEN MATCHED THEN UPDATE SET b = s.b", "TRUNCATE TABLE t",
        "DROP TABLE t", "ALTER TABLE t ADD COLUMN z INT", "COMMENT ON TABLE t IS 'c'", "COMMENT ON COLUMN t.a IS 'c'",
        "CREATE SEQUENCE sq9", "SELECT sq.NEXTVAL", "CREATE TEMPORARY STAGE tsg", "CREATE TAG tg9",
        "CREATE FUNCTION f9(x INT) RETURNS INT AS 'x'", "ALTER TASK tk RESUME", "EXECUTE TASK tk",
        "CREATE STREAM st9 ON TABLE loc.s.t2",
    };

    /** Statements a session standing in REP runs: they change another database, or an object of the account. */
    private static final String[][] RUN_FROM_INSIDE = {
        {"CREATE TABLE loc.s.fromrep (a INT)", "Table FROMREP successfully created."},
        {"INSERT INTO loc.s.fromrep SELECT a FROM t", "1"},
        {"CREATE TABLE loc.s.cloned CLONE t", "Table CLONED successfully created."},
        {"DROP TABLE loc.s.fromrep", "FROMREP successfully dropped."},
        {"CREATE WAREHOUSE w1", "Warehouse W1 successfully created."},
        {"ALTER WAREHOUSE w1 SET COMMENT = 'c'", "Statement executed successfully."},
        {"DROP WAREHOUSE w1", "W1 successfully dropped."},
        {"CREATE ROLE r2", "Role R2 successfully created."},
        {"ALTER ROLE r2 SET COMMENT = 'c'", "Statement executed successfully."},
        {"DROP ROLE r2", "R2 successfully dropped."},
        {"CREATE USER u1", "User U1 successfully created."},
        {"ALTER USER u1 SET COMMENT = 'c'", "Statement executed successfully."},
        {"DROP USER u1", "U1 successfully dropped."},
        {"CREATE RESOURCE MONITOR rm1 WITH CREDIT_QUOTA = 1", "Resource monitor RM1 successfully created."},
        {"DROP RESOURCE MONITOR rm1", "RM1 successfully dropped."},
        {"CREATE SHARE sh1", "Share SH1 successfully created."},
        {"DROP SHARE sh1", "SH1 successfully dropped."},
        {"CREATE NETWORK POLICY np1 ALLOWED_IP_LIST = ('1.2.3.4')", "Network policy NP1 is created."},
        {"DROP NETWORK POLICY np1", "NP1 successfully dropped."},
        {"CREATE COMPUTE POOL cp1 MIN_NODES = 1 MAX_NODES = 1 INSTANCE_FAMILY = CPU_X64_XS",
            "Compute pool CP1 successfully created."},
        {"DROP COMPUTE POOL cp1", "CP1 successfully dropped."},
        {"CREATE SECURITY INTEGRATION si1 TYPE = SCIM SCIM_CLIENT = 'GENERIC' RUN_AS_ROLE = 'R1'",
            "Integration SI1 successfully created."},
        {"ALTER SECURITY INTEGRATION si1 SET COMMENT = 'c'", "Statement executed successfully."},
        {"DROP INTEGRATION si1", "SI1 successfully dropped."},
        {"CREATE NOTIFICATION INTEGRATION ni1 TYPE = EMAIL ENABLED = TRUE", "Integration NI1 successfully created."},
        {"CREATE EXTERNAL VOLUME ev1 STORAGE_LOCATIONS = ((NAME = 'a' STORAGE_PROVIDER = 'S3' STORAGE_BASE_URL ="
            + " 's3://b/' STORAGE_AWS_ROLE_ARN = 'arn:aws:iam::123456789012:role/r'))", "EV1 successfully created."},
        {"DROP EXTERNAL VOLUME ev1", "EV1 successfully dropped."},
        {"CREATE FAILOVER GROUP fg1 OBJECT_TYPES = DATABASES ALLOWED_DATABASES = loc ALLOWED_ACCOUNTS = org1.acc1",
            "Failover group FG1 successfully created."},
        {"DROP FAILOVER GROUP fg1", "FG1 successfully dropped."},
        {"CREATE CONNECTION cn1", "Connection CN1 successfully created."},
        {"ALTER CONNECTION cn1 SET COMMENT = 'c'", "Statement executed successfully."},
        {"COMMENT ON CONNECTION cn1 IS 'c'", "Statement executed successfully."},
        {"DROP CONNECTION cn1", "CN1 successfully dropped."},
        {"CREATE REPLICATION GROUP rg1 OBJECT_TYPES = DATABASES ALLOWED_DATABASES = loc ALLOWED_ACCOUNTS = org1.acc1",
            "Replication group RG1 successfully created."},
        {"DROP REPLICATION GROUP rg1", "RG1 successfully dropped."},
        {"COMMENT ON WAREHOUSE w0 IS 'c'", "Statement executed successfully."},
        {"COMMENT ON ROLE r1 IS 'c'", "Statement executed successfully."},
        {"CREATE STORAGE INTEGRATION sti1 TYPE = EXTERNAL_STAGE STORAGE_PROVIDER = 'S3' ENABLED = TRUE"
            + " STORAGE_AWS_ROLE_ARN = 'arn:aws:iam::123456789012:role/r' STORAGE_ALLOWED_LOCATIONS = ('s3://b/')",
            "Integration STI1 successfully created."},
        {"ALTER STORAGE INTEGRATION sti1 SET COMMENT = 'c'", "Statement executed successfully."},
        {"DROP STORAGE INTEGRATION sti1", "STI1 successfully dropped."},
        {"CREATE CATALOG INTEGRATION ci1 CATALOG_SOURCE = OBJECT_STORE TABLE_FORMAT = ICEBERG ENABLED = TRUE",
            "Integration CI1 successfully created."},
        {"GRANT USAGE ON WAREHOUSE w0 TO ROLE r1", "Statement executed successfully."},
        {"GRANT ROLE r1 TO ROLE SYSADMIN", "Statement executed successfully."},
        {"CREATE DATABASE made", "Database MADE successfully created."},
        {"USE SCHEMA rep.s", "Statement executed successfully."},
        {"ALTER SESSION SET QUERY_TAG = 'q'", "Statement executed successfully."},
        {"ALTER ACCOUNT SET QUERY_TAG = 'q'", "Statement executed successfully."},
        {"SET v1 = 1", "Statement executed successfully."},
        {"USE WAREHOUSE w0", "Statement executed successfully."},
        {"SELECT COUNT(*) FROM t", "1"},
        {"SELECT a FROM v", "1"},
        {"SELECT f(1)", "2"},
    };

    /** What reads REP, grants on it, or is the secondary database's own, run from another database. */
    private static final String[][] RUN = {
        {"SELECT a, b FROM rep.s.t", "1|x"},
        {"SELECT * FROM rep.s.v", "1"},
        {"SELECT rep.s.f(1)", "2"},
        {"SELECT COUNT(*) FROM rep.s.st", "0"},
        {"DESCRIBE TABLE rep.s.t", "A|NUMBER(38,0)|COLUMN|Y|null|N|N|null|null|null|null|null|null"
            + " ;; B|VARCHAR(16777216)|COLUMN|Y|null|N|N|null|null|null|null|null|null"},
        {"SELECT GET_DDL('TABLE', 'rep.s.t')", "create or replace TABLE T ( | \tA NUMBER(38,0), | \tB VARCHAR(16777216) | );"},
        {"DESCRIBE DATABASE rep", "<TS>|INFORMATION_SCHEMA|SCHEMA ;; <TS>|PUBLIC|SCHEMA ;; <TS>|S|SCHEMA"},
        {"SELECT COUNT(*) FROM rep.information_schema.tables WHERE table_schema = 'S'", "2"},
        {"CREATE TABLE loc.s.c1 CLONE rep.s.t", "Table C1 successfully created."},
        {"CREATE TABLE loc.s.c2 AS SELECT * FROM rep.s.t", "Table C2 successfully created."},
        {"CREATE SCHEMA loc.cs CLONE rep.s", "Schema CS successfully created."},
        {"INSERT INTO loc.s.t2 SELECT a, b FROM rep.s.t", "1"},
        {"CREATE VIEW loc.s.vr AS SELECT a FROM rep.s.t", "View VR successfully created."},
        {"CALL rep.s.reads()", "1"},
        // Privileges on a secondary database and its objects are granted in its own account.
        {"GRANT USAGE ON DATABASE rep TO ROLE r1", "Statement executed successfully."},
        {"GRANT USAGE ON SCHEMA rep.s TO ROLE r1", "Statement executed successfully."},
        {"GRANT SELECT ON TABLE rep.s.t TO ROLE r1", "Statement executed successfully."},
        {"GRANT SELECT ON ALL TABLES IN SCHEMA rep.s TO ROLE r1", "Statement executed successfully. 1 objects affected."},
        {"GRANT SELECT ON FUTURE TABLES IN SCHEMA rep.s TO ROLE r1", "Statement executed successfully."},
        {"REVOKE SELECT ON TABLE rep.s.t FROM ROLE r1", "Statement executed successfully. 1 objects affected."},
        {"GRANT DATABASE ROLE rep.dr TO ROLE r1", "Statement executed successfully."},
        // Its comment and its parameters are the secondary's own.
        {"ALTER DATABASE rep SET COMMENT = 'c'", "Statement executed successfully."},
        {"ALTER DATABASE rep UNSET COMMENT", "Statement executed successfully."},
        {"ALTER DATABASE rep SET DATA_RETENTION_TIME_IN_DAYS = 2", "Statement executed successfully."},
        {"ALTER DATABASE rep UNSET DATA_RETENTION_TIME_IN_DAYS", "Statement executed successfully."},
        {"COMMENT ON DATABASE rep IS 'c2'", "Statement executed successfully."},
        {"USE DATABASE rep", "Statement executed successfully."},
        {"USE SCHEMA rep.s", "Statement executed successfully."},
        {"USE SCHEMA loc.s", "Statement executed successfully."},
    };

    private DatabaseEngine engine;

    @BeforeEach
    public void setUp() {
        engine = ReplicationAccounts.account("ORG1", "ACC2", "LOC2");
        final String[] setup = {
            "CREATE DATABASE rep", "CREATE SCHEMA rep.s", "USE SCHEMA rep.s",
            "CREATE TABLE t (a INT, b VARCHAR)", "INSERT INTO t VALUES (1, 'x')",
            "CREATE VIEW v AS SELECT a FROM t", "CREATE SEQUENCE sq", "CREATE FILE FORMAT ff TYPE = CSV",
            "CREATE STAGE sg", "CREATE FUNCTION f(x INT) RETURNS INT AS 'x + 1'",
            "CREATE PROCEDURE p() RETURNS INT LANGUAGE SQL AS"
                + " 'BEGIN INSERT INTO rep.s.t VALUES (9, ''p''); RETURN 1; END'",
            "CREATE PROCEDURE reads() RETURNS INT LANGUAGE SQL AS"
                + " 'DECLARE n INT; BEGIN SELECT COUNT(*) INTO :n FROM rep.s.t; RETURN n; END'",
            "CREATE STREAM st ON TABLE t", "CREATE TASK tk SCHEDULE = '60 MINUTE' AS SELECT 1",
            "CREATE TAG tg", "CREATE MASKING POLICY mp AS (v VARCHAR) RETURNS VARCHAR -> v",
            "CREATE DATABASE ROLE rep.dr",
            "CREATE DATABASE loc", "CREATE SCHEMA loc.s", "CREATE TABLE loc.s.t2 (a INT, b VARCHAR)",
            "CREATE TAG loc.s.tg0",
            "CREATE PROCEDURE loc.s.writes() RETURNS INT LANGUAGE SQL AS"
                + " 'BEGIN INSERT INTO rep.s.t VALUES (9, ''p''); RETURN 1; END'",
            "CREATE ROLE r1", "CREATE WAREHOUSE w0", "USE SCHEMA loc.s",
        };
        for (final String sql : setup) {
            final String answered = answer(engine, sql);
            assertFalse(answered.startsWith("REFUSED"), sql + " => " + answered);
        }
        engine.getCatalog().getDatabase("REP").setReplicaOf("ORG1.ACC1.SALES");
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    /** What REP holds, to see that a refused statement changed none of it. */
    private String content() {
        return answer(engine, "SELECT a, b FROM rep.s.t ORDER BY a") + " # "
            + answer(engine, "SELECT COUNT(*) FROM rep.information_schema.tables") + " # "
            + answer(engine, "SELECT COUNT(*) FROM rep.information_schema.schemata") + " # "
            + answer(engine, "SELECT COUNT(*) FROM loc.s.t2");
    }

    @Test
    public void everyStatementThatWouldChangeItIsRefused() {
        final String before = content();
        for (final String sql : CHANGES) {
            assertEngineAnswer(READ_ONLY, engine, sql);
        }
        assertEquals(before, content());
        // The sequence stands where it stood.
        engine.getCatalog().getDatabase("REP").setReplicaOf(null);
        assertEngineAnswer("1", engine, "SELECT rep.s.sq.NEXTVAL");
    }

    @Test
    public void aSessionStandingInItChangesNothingOfItByAnUnqualifiedName() {
        engine.execute("USE SCHEMA rep.s");
        final String before = content();
        for (final String sql : CHANGES_IN_CURRENT_DATABASE) {
            assertEngineAnswer(READ_ONLY, engine, sql);
        }
        assertEquals(before, content());
        for (final String[] cell : RUN_FROM_INSIDE) {
            assertEngineAnswer(cell[1], engine, cell[0]);
        }
    }

    @Test
    public void aStreamAndASequenceOfAnotherDatabaseMoveBesideIt() {
        // Neither name is one the secondary database holds, and it holds a schema without any such object.
        for (final String sql : new String[] {"CREATE TABLE loc.s.src (a INT, b VARCHAR)",
            "CREATE TABLE loc.s.dst (a INT, b VARCHAR)", "CREATE STREAM loc.s.own ON TABLE loc.s.src",
            "CREATE SEQUENCE loc.s.nums", "INSERT INTO loc.s.src VALUES (1, 'x')"}) {
            engine.execute(sql);
        }
        assertEngineAnswer("1", engine, "INSERT INTO loc.s.dst SELECT a, b FROM loc.s.own");
        assertEngineAnswer("0", engine, "SELECT COUNT(*) FROM loc.s.own");
        engine.execute("INSERT INTO loc.s.src VALUES (1, 'y'), (2, 'z')");
        assertEngineAnswer("1|1", engine, "MERGE INTO loc.s.dst d USING loc.s.own o ON d.a = o.a"
            + " WHEN MATCHED THEN UPDATE SET b = o.b WHEN NOT MATCHED THEN INSERT VALUES (o.a, o.b)");
        assertEngineAnswer("0", engine, "SELECT COUNT(*) FROM loc.s.own");
        assertEngineAnswer("1|y ;; 2|z", engine, "SELECT a, b FROM loc.s.dst ORDER BY a");
        engine.execute("INSERT INTO loc.s.src VALUES (3, 'w')");
        assertEngineAnswer("Table TAKEN successfully created.", engine,
            "CREATE TABLE loc.s.taken AS SELECT a FROM loc.s.own");
        assertEngineAnswer("0", engine, "SELECT COUNT(*) FROM loc.s.own");
        assertEngineAnswer("1", engine, "SELECT * EXCLUDE column1 FROM TABLE(GETNEXTVAL(loc.s.nums))");
        assertEngineAnswer("2", engine, "SELECT loc.s.nums.NEXTVAL");
        // One of the same name as the secondary's moves too, and the secondary's still does not.
        engine.execute("CREATE STREAM loc.s.st ON TABLE loc.s.src");
        engine.execute("CREATE SEQUENCE loc.s.sq");
        engine.execute("INSERT INTO loc.s.src VALUES (4, 'v')");
        assertEngineAnswer("1", engine, "INSERT INTO loc.s.dst SELECT a, b FROM loc.s.st");
        assertEngineAnswer("1", engine, "SELECT * EXCLUDE column1 FROM TABLE(GETNEXTVAL(loc.s.sq))");
        assertEngineAnswer(READ_ONLY, engine, "INSERT INTO loc.s.dst SELECT a, b FROM rep.s.st");
        assertEngineAnswer(READ_ONLY, engine, "SELECT * FROM TABLE(GETNEXTVAL(rep.s.sq))");
    }

    @Test
    public void aProcedureAndABlockAreRefusedAtTheStatementThatWrites() {
        final String refused = "REFUSED Uncaught exception of type 'STATEMENT_ERROR' on line 1 at position 6 :"
            + " Database 'REP' is read-only";
        assertEngineAnswer(refused, engine, "CALL loc.s.writes()");
        assertEngineAnswer(refused, engine, "CALL rep.s.p()");
        assertEngineAnswer(refused, engine, "BEGIN INSERT INTO rep.s.t VALUES (6, 'b'); END");
        assertEngineAnswer(refused, engine, "EXECUTE IMMEDIATE $$BEGIN CREATE TABLE rep.s.n (a INT); END$$");
        assertEngineAnswer("REFUSED DML operation to table LOC.S.T2 failed on column A with error:"
            + " Database 'REP' is read-only", engine, "INSERT INTO loc.s.t2 SELECT rep.s.sq.NEXTVAL, 'q'");
        assertEngineAnswer("1|x", engine, "SELECT a, b FROM rep.s.t");
    }

    @Test
    public void readingItGrantingOnItAndItsOwnStatementsRun() {
        for (final String[] cell : RUN) {
            assertEngineAnswer(cell[1], engine, cell[0]);
        }
        // Cloned, it is an ordinary database: neither a secondary nor read-only.
        assertEngineAnswer("Database RC successfully created.", engine, "CREATE DATABASE rc CLONE rep");
        assertEngineAnswer("AWS_US_EAST_1|<TS>|ACC2|REP|c2|false|ORG1.ACC1.SALES|||ORG1|LOC2", engine,
            "SHOW REPLICATION DATABASES");
        assertEngineAnswer("1", engine, "INSERT INTO rc.s.t VALUES (2, 'y')");
        assertEngineAnswer("RC successfully dropped.", engine, "DROP DATABASE rc");
        // Renamed, it is the same secondary database under its new name.
        assertEngineAnswer("Statement executed successfully.", engine, "ALTER DATABASE rep RENAME TO rep2");
        assertEngineAnswer("<TS>|REP2|N|N|ORG1.ACC1.SALES|SYSADMIN|c2||1|STANDARD|ROLE|null|null|null", engine,
            "SHOW DATABASES LIKE 'REP2'");
        assertEngineAnswer("REFUSED Database 'REP2' is read-only", engine, "CREATE TABLE rep2.s.n (a INT)");
        // Replaced or dropped, it is gone as any database is.
        assertEngineAnswer("Database REP2 successfully created.", engine, "CREATE OR REPLACE DATABASE rep2");
        assertEngineAnswer("", engine, "SHOW REPLICATION DATABASES");
        assertEngineAnswer("Table N successfully created.", engine, "CREATE TABLE rep2.public.n (a INT)");
    }

    @Test
    public void aDatabaseThatIsNoSecondaryIsChangedAsEver() {
        engine.getCatalog().getDatabase("REP").setReplicaOf(null);
        assertEngineAnswer("1", engine, "INSERT INTO rep.s.t VALUES (2, 'y')");
        assertEngineAnswer("Table N successfully created.", engine, "CREATE TABLE rep.s.n (a INT)");
        assertEngineAnswer("Schema S2 successfully created.", engine, "CREATE SCHEMA rep.s2");
    }
}
