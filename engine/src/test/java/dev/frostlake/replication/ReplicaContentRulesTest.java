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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a refresh of a secondary database carries, kind by kind, as the documentation of database replication states
 * it: what arrives as it is, what arrives in another state, and what stays behind. The secondary database here has
 * a name of its own, so everything that names the database is seen under the secondary's name.
 */
public class ReplicaContentRulesTest {

    private ReplicaTestAccount primary;
    private ReplicaTestAccount secondary;
    private Path inputs;

    @BeforeEach
    public void start() throws IOException {
        // The file PUT from lies in a directory of its own, apart from any engine's data.
        inputs = Files.createTempDirectory("replica_content_inputs_");
        final Path csv = inputs.resolve("f1.csv");
        Files.write(csv, "5\n".getBytes(StandardCharsets.UTF_8));
        primary = ReplicaTestAccount.open("PRIM", false);
        secondary = ReplicaTestAccount.open("SEC", false);
        primary.run(
            "CREATE WAREHOUSE wh",
            "CREATE ROLE r1",
            "CREATE DATABASE src COMMENT = 'primary comment' DATA_RETENTION_TIME_IN_DAYS = 2",
            "USE SCHEMA src.public",
            "CREATE TABLE perm (id INT) COMMENT = 'a table'",
            "CREATE TRANSIENT TABLE tr (id INT)",
            "CREATE TEMPORARY TABLE tmp (id INT)",
            "CREATE HYBRID TABLE hy (id INT PRIMARY KEY)",
            "CREATE EVENT TABLE ev",
            "CREATE SEQUENCE seq START = 10 INCREMENT = 5",
            "SELECT seq.NEXTVAL",
            "SELECT seq.NEXTVAL",
            "CREATE TABLE withdef (id INT DEFAULT seq.NEXTVAL, v VARCHAR)",
            "CREATE TABLE parent (id INT PRIMARY KEY)",
            "CREATE TABLE child (id INT, pid INT REFERENCES parent (id))",
            "CREATE VIEW v AS SELECT id FROM perm",
            "CREATE SECURE VIEW sv AS SELECT id FROM perm",
            "CREATE MATERIALIZED VIEW mv AS SELECT id FROM perm",
            "CREATE FILE FORMAT ff TYPE = CSV",
            "CREATE STAGE st",
            "PUT 'file://" + csv + "' @st AUTO_COMPRESS = FALSE",
            "CREATE PIPE pp AS COPY INTO perm FROM @st",
            "CREATE FUNCTION fn() RETURNS INT AS '1'",
            "CREATE PROCEDURE pr() RETURNS INT LANGUAGE SQL AS 'BEGIN RETURN 1; END'",
            "CREATE STREAM s ON TABLE perm",
            "INSERT INTO perm VALUES (1), (2)",
            "INSERT INTO tr VALUES (3)",
            "INSERT INTO tmp VALUES (4)",
            "CREATE TASK t_resumed WAREHOUSE = wh SCHEDULE = '60 MINUTE' AS SELECT 1",
            "ALTER TASK t_resumed RESUME",
            "CREATE TASK t_never WAREHOUSE = wh SCHEDULE = '60 MINUTE' AS SELECT 1",
            "CREATE ALERT al WAREHOUSE = wh SCHEDULE = '60 MINUTE' IF (EXISTS (SELECT 1)) THEN SELECT 1",
            "ALTER ALERT al RESUME",
            "CREATE DYNAMIC TABLE dt TARGET_LAG = '1 hour' WAREHOUSE = wh AS SELECT id FROM perm",
            "CREATE MASKING POLICY mp AS (val VARCHAR) RETURNS VARCHAR -> '***'",
            "CREATE TABLE masked (name VARCHAR MASKING POLICY mp)",
            "INSERT INTO masked VALUES ('secret')",
            "CREATE ROW ACCESS POLICY rap AS (x INT) RETURNS BOOLEAN -> x > 1",
            "CREATE TABLE guarded (x INT) WITH ROW ACCESS POLICY rap ON (x)",
            "INSERT INTO guarded VALUES (1), (2)",
            "CREATE TAG tg",
            "ALTER TABLE perm SET TAG tg = 'gold'",
            "GRANT SELECT ON TABLE perm TO ROLE r1",
            "CREATE SCHEMA kept DATA_RETENTION_TIME_IN_DAYS = 3 COMMENT = 'schema comment'",
            "CREATE SECRET public.sec TYPE = GENERIC_STRING SECRET_STRING = 'x'",
            "CREATE NETWORK RULE public.nr TYPE = IPV4 VALUE_LIST = ('1.2.3.4') MODE = INGRESS",
            "USE SCHEMA src.public");
        secondary.run("CREATE ROLE r1");
        secondary.replicate("rep", primary, "src");
        secondary.refresh("REP", primary, "SRC");
    }

    @AfterEach
    public void stop() {
        primary.close();
        secondary.close();
        final File[] left = inputs.toFile().listFiles();
        if (left != null) {
            for (final File file : left) {
                file.delete();
            }
        }
        inputs.toFile().delete();
    }

    @Test
    public void permanentAndTransientTablesArriveWithTheirRowsAndTemporaryHybridAndEventTablesStayBehind() {
        secondary.assertEngineAnswer("CHILD ;; DT ;; GUARDED ;; MASKED ;; PARENT ;; PERM ;; TR ;; WITHDEF",
            "SELECT table_name FROM rep.information_schema.tables WHERE table_schema = 'PUBLIC'"
                + " AND table_type = 'BASE TABLE' ORDER BY 1");
        secondary.assertEngineAnswer("1 ;; 2", "SELECT id FROM rep.public.perm ORDER BY 1");
        secondary.assertEngineAnswer("3", "SELECT id FROM rep.public.tr");
        secondary.assertEngineAnswer("a table",
            "SELECT comment FROM rep.information_schema.tables WHERE table_name = 'PERM'");
        secondary.assertEngineAnswer("YES",
            "SELECT is_transient FROM rep.information_schema.tables WHERE table_name = 'TR'");
    }

    @Test
    public void aSchemaArrivesWithItsCommentAndTheParametersSetOnItAndTheDatabaseKeepsItsOwn() {
        secondary.assertEngineAnswer("INFORMATION_SCHEMA ;; KEPT|schema comment ;; PUBLIC",
            "SELECT schema_name || NVL2(NULLIF(comment, 'Views describing the contents of schemas in this database'),"
                + " '|' || comment, '') FROM rep.information_schema.schemata ORDER BY 1");
        secondary.assertEngineAnswer(
            "DATA_RETENTION_TIME_IN_DAYS|3|1|SCHEMA|number of days to retain the old version of deleted/updated data"
                + "|NUMBER", "SHOW PARAMETERS LIKE 'DATA_RETENTION_TIME_IN_DAYS' IN SCHEMA rep.kept");
        // A parameter and a comment set on the primary database are the primary's.
        secondary.assertEngineAnswer(
            "DATA_RETENTION_TIME_IN_DAYS|1|1||number of days to retain the old version of deleted/updated data|NUMBER",
            "SHOW PARAMETERS LIKE 'DATA_RETENTION_TIME_IN_DAYS' IN DATABASE rep");
        secondary.assertEngineAnswer("", "SELECT NVL(comment, '') FROM rep.information_schema.databases"
            + " WHERE database_name = 'REP'");
    }

    @Test
    public void viewsArriveAndReadTheSecondaryDatabasesRows() {
        secondary.assertEngineAnswer("1 ;; 2", "SELECT id FROM rep.public.v ORDER BY 1");
        secondary.assertEngineAnswer("1 ;; 2", "SELECT id FROM rep.public.sv ORDER BY 1");
        secondary.assertEngineAnswer("1 ;; 2", "SELECT id FROM rep.public.mv ORDER BY 1");
        secondary.assertEngineAnswer("SV|YES ;; V|NO",
            "SELECT table_name, is_secure FROM rep.information_schema.views WHERE table_schema = 'PUBLIC' ORDER BY 1");
    }

    @Test
    public void aSequenceArrivesAtThePrimarysPositionAndAColumnDefaultDrawsFromTheSecondarysOwn() {
        secondary.assertEngineListing("SEQ|REP|PUBLIC|20|5|<TIME>|SYSADMIN||ROLE|N",
            "SHOW SEQUENCES IN SCHEMA rep.public");
        secondary.assertEngineAnswer("""
            create or replace TABLE WITHDEF (
            \tID NUMBER(38,0) DEFAULT REP.PUBLIC.SEQ.NEXTVAL,
            \tV VARCHAR(16777216)
            );""", "SELECT GET_DDL('table', 'rep.public.withdef')");
    }

    @Test
    public void aForeignKeyNamesTheSecondaryDatabasesTable() {
        secondary.assertEngineAnswer("""
            create or replace TABLE CHILD (
            \tID NUMBER(38,0),
            \tPID NUMBER(38,0),
            \tforeign key (PID) references REP.PUBLIC.PARENT(ID)
            );""", "SELECT GET_DDL('table', 'rep.public.child')");
    }

    @Test
    public void stagesPipesAndSecretsStayBehindAndFileFormatsAndNetworkRulesArrive() {
        secondary.assertEngineAnswer("", "SHOW STAGES IN SCHEMA rep.public");
        secondary.assertEngineAnswer("", "SHOW PIPES IN SCHEMA rep.public");
        secondary.assertEngineAnswer("", "SHOW SECRETS IN SCHEMA rep.public");
        secondary.assertEngineListing("<TIME>|NR|REP|PUBLIC|SYSADMIN||IPV4|INGRESS|1|ROLE",
            "SHOW NETWORK RULES IN SCHEMA rep.public");
        secondary.assertEngineAnswer("FF|CSV",
            "SELECT file_format_name, file_format_type FROM rep.information_schema.file_formats");
        // The primary keeps its stage and the file on it.
        assertEquals("1", primary.say("SELECT COUNT(*) FROM @src.public.st"));
    }

    @Test
    public void functionsAndProceduresArriveAndRun() {
        secondary.assertEngineAnswer("1", "SELECT rep.public.fn()");
        secondary.assertEngineAnswer("1", "CALL rep.public.pr()");
    }

    @Test
    public void aStreamArrivesWithTheChangesItHadNotConsumedOnTheTableOfTheSecondaryDatabase() {
        secondary.assertEngineListing(
            "<TIME>|S|REP|PUBLIC|SYSADMIN||REP.PUBLIC.PERM|Table|REP.PUBLIC.PERM|DELTA|false|DEFAULT|<TIME>|N/A|ROLE",
            "SHOW STREAMS IN SCHEMA rep.public");
        secondary.assertEngineAnswer("1|INSERT ;; 2|INSERT",
            "SELECT id, METADATA$ACTION FROM rep.public.s ORDER BY 1");
    }

    @Test
    public void aResumedTaskArrivesSuspendedAndATaskNeverResumedOrRunDoesNotArrive() {
        secondary.assertEngineListing("<TIME>|T_RESUMED|<ID>|REP|PUBLIC|SYSADMIN||WH|60 MINUTE|[]|suspended|SELECT 1"
            + "|null|false|null|null|null|ROLE|null|{\"Predecessors\":[]}|null|null|null|null|null|NO_OVERLAP|SYSTEM",
            "SHOW TASKS IN SCHEMA rep.public");
        assertEquals("started", primary.say("SHOW TASKS LIKE 'T_RESUMED' IN SCHEMA src.public").split("\\|")[10]);
    }

    @Test
    public void anAlertArrivesSuspended() {
        secondary.assertEngineListing("<TIME>|AL|REP|PUBLIC|SYSADMIN||WH|60 MINUTE|suspended|SELECT 1|SELECT 1|ROLE"
            + "|null|null|null", "SHOW ALERTS IN SCHEMA rep.public");
    }

    @Test
    public void aDynamicTableArrivesWithTheRowsOfItsLastRefresh() {
        secondary.assertEngineAnswer("1 ;; 2", "SELECT id FROM rep.public.dt ORDER BY 1");
    }

    @Test
    public void policiesAndTagsArriveWithWhatTheyAreSetOn() {
        secondary.assertEngineAnswer("***", "SELECT name FROM rep.public.masked");
        secondary.assertEngineAnswer("2", "SELECT x FROM rep.public.guarded");
        secondary.assertEngineAnswer("gold", "SELECT SYSTEM$GET_TAG('rep.public.tg', 'rep.public.perm', 'table')");
    }

    @Test
    public void noPrivilegeArrivesAndTheSecondaryDatabasesOwnerOwnsWhatArrives() {
        secondary.assertEngineListing("<TIME>|OWNERSHIP|TABLE|REP.PUBLIC.PERM|ROLE|SYSADMIN|true|SYSADMIN|ROLE",
            "SHOW GRANTS ON TABLE rep.public.perm");
    }

    @Test
    public void noHistoryFromBeforeTheRefreshArrives() {
        secondary.assertEngineAnswer("REFUSED Time travel data is not available for table PERM. The requested time is"
            + " either beyond the allowed time travel period or before the object creation time.",
            "SELECT id FROM rep.public.perm AT (OFFSET => -3600)");
    }
}
