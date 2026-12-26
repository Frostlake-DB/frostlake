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

package dev.frostlake.security;

import dev.frostlake.storage.Row;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What reaches a stage's files or a sequence's values without naming a table: the stage functions and INFER_SCHEMA
 * need READ on an internal stage and USAGE on an external one, a sequence is read with any privilege on it and is
 * unknown to a role that holds none, and an EXPLAIN asks what the statement it explains needs. A view, an
 * owner's-rights procedure and a table's column defaults read with their owner's rights.
 */
public class StageAndSequencePrivilegeTest extends UnprivilegedRoleTestSupport {

    private static final String[] URL_FUNCTIONS = {"GET_PRESIGNED_URL", "BUILD_STAGE_FILE_URL", "BUILD_SCOPED_FILE_URL",
        "GET_ABSOLUTE_PATH"};

    private static String notAuthorized(final String stage, final String function) {
        return "SQL compilation error: Stage '" + stage + "' provided to the function '" + function
            + "' does not exist or is not authorized.";
    }

    @Test
    public void aStageFunctionAsksReadOnAnInternalStage() {
        prepare("CREATE STAGE st", "CREATE STAGE ext URL = 's3://bucket/x/'");
        for (final String function : URL_FUNCTIONS) {
            assertEquals(notAuthorized("@st", function), refusal("SELECT " + function + "(@st, 'f')"));
            assertEquals(notAuthorized("@st", function), refusal("SELECT " + function + "('@st', 'f')"));
        }
        assertEquals(notAuthorized("@ext", "GET_STAGE_LOCATION"), refusal("SELECT GET_STAGE_LOCATION(@ext)"));
        prepare("GRANT READ ON STAGE st TO ROLE r1", "GRANT USAGE ON STAGE ext TO ROLE r1");
        for (final String function : URL_FUNCTIONS) {
            assertTrue(scalar("SELECT " + function + "(@st, 'f')").contains("/"), function);
        }
        assertEquals("s3://bucket/x/", scalar("SELECT GET_STAGE_LOCATION(@ext)"));
        assertEquals("s3://bucket/x/f", scalar("SELECT GET_ABSOLUTE_PATH(@ext, 'f')"));
    }

    @Test
    public void aViewAndAProcedureReachTheirOwnersStageAndSequence() {
        prepare("CREATE STAGE st", "CREATE SEQUENCE sq", "CREATE TABLE names (n VARCHAR)",
            "INSERT INTO names VALUES ('a'), ('b')",
            "CREATE VIEW urls AS SELECT BUILD_STAGE_FILE_URL(@st, n) u FROM names",
            "CREATE VIEW numbers AS SELECT sq.NEXTVAL n FROM names",
            "CREATE PROCEDURE p() RETURNS INT LANGUAGE SQL EXECUTE AS OWNER AS "
                + "'BEGIN LET n INT := (SELECT sq.NEXTVAL); RETURN n; END'",
            "GRANT SELECT ON VIEW urls TO ROLE r1", "GRANT SELECT ON VIEW numbers TO ROLE r1",
            "GRANT USAGE ON PROCEDURE p() TO ROLE r1");
        assertEquals(2, query("SELECT * FROM urls").getRows().size());
        assertEquals("[[1], [2]]", rows("SELECT * FROM numbers"));
        assertEquals("3", String.valueOf(query("CALL p()").getRows().get(0).getValues().get(0)));
    }

    @Test
    public void inferSchemaAndADirectoryTableAskToReadTheStage() throws IOException {
        final Path file = Files.createTempFile("infer", ".csv");
        try {
            Files.writeString(file, "a,b\n1,x\n");
            prepare("CREATE STAGE st DIRECTORY = (ENABLE = TRUE)", "PUT 'file://" + file + "' @st AUTO_COMPRESS = FALSE",
                "ALTER STAGE st REFRESH", "CREATE FILE FORMAT ff TYPE = CSV PARSE_HEADER = TRUE",
                "GRANT USAGE ON FILE FORMAT ff TO ROLE r1");
            final String infer = "SELECT COLUMN_NAME FROM TABLE(INFER_SCHEMA(LOCATION => '@st', FILE_FORMAT => 'ff'))";
            final String directory = "SELECT RELATIVE_PATH FROM DIRECTORY(@st)";
            final String staged = "SELECT FL_GET_RELATIVE_PATH(TO_FILE('@st/" + file.getFileName() + "'))";
            assertHidden("Stage", "STAGE", "D.S.ST", infer);
            assertEquals(notAuthorized("@st", "DIRECTORY"), refusal(directory));
            assertTrue(refusal(staged).startsWith("Remote file '@st/" + file.getFileName() + "' was not found."));
            prepare("GRANT READ ON STAGE st TO ROLE r1");
            assertEquals(2, query(infer).getRows().size());
            assertEquals(file.getFileName().toString(), scalar(directory));
            assertEquals(file.getFileName().toString(), scalar(staged));
        } finally {
            Files.deleteIfExists(file);
        }
    }

    @Test
    public void aSequenceIsReadWithAnyPrivilegeOnIt() {
        prepare("CREATE SEQUENCE sq", "CREATE TABLE t (a INT)", "GRANT SELECT, INSERT ON TABLE t TO ROLE r1");
        assertEquals("SQL compilation error: error line 1 at position 7\ninvalid identifier 'SQ.NEXTVAL'",
            refusal("SELECT sq.NEXTVAL"));
        assertEquals("SQL compilation error: error line 1 at position 37\ninvalid identifier 'SQ'",
            refusal("SELECT NEXTVAL FROM TABLE(GETNEXTVAL(sq))"));
        prepare("GRANT MONITOR ON SEQUENCE sq TO ROLE r1");
        assertEquals("1", scalar("SELECT sq.NEXTVAL"));
        assertEquals("[[2]]", rows("SELECT NEXTVAL FROM TABLE(GETNEXTVAL(sq))"));
        run("INSERT INTO t VALUES (sq.NEXTVAL)");
        assertEquals("[[3]]", rows("SELECT a FROM t"));
    }

    @Test
    public void aColumnsDefaultDrawsForWhoeverWritesTheTable() {
        prepare("CREATE SEQUENCE sq", "CREATE TABLE t (a INT, n INT DEFAULT sq.NEXTVAL, m INT DEFAULT sq.NEXTVAL + 100)",
            "GRANT SELECT, INSERT ON TABLE t TO ROLE r1");
        run("INSERT INTO t (a) VALUES (7)");
        assertEquals("[[7, 1, 102]]", rows("SELECT a, n, m FROM t"));
        prepare("GRANT CREATE TABLE ON SCHEMA d.s TO ROLE r1");
        assertEquals("SQL compilation error: error line 1 at position 39\ninvalid identifier 'SQ.NEXTVAL'",
            refusal("CREATE TABLE own (a INT, n INT DEFAULT sq.NEXTVAL)"));
        prepare("GRANT USAGE ON SEQUENCE sq TO ROLE r1");
        run("CREATE TABLE own (a INT, n INT DEFAULT sq.NEXTVAL)", "INSERT INTO own (a) VALUES (8)");
        assertEquals("[[8, 3]]", rows("SELECT a, n FROM own"));
    }

    @Test
    public void explainAsksWhatTheStatementAsks() {
        prepare("CREATE TABLE t (a INT)", "CREATE VIEW v AS SELECT a FROM t", "GRANT CREATE TABLE ON SCHEMA d.s TO ROLE r1");
        assertHidden("Object", "TABLE", "T", "EXPLAIN SELECT * FROM t");
        prepare("GRANT REFERENCES ON TABLE t TO ROLE r1", "GRANT REFERENCES ON VIEW v TO ROLE r1");
        assertNeeds("SELECT", "TABLE", "T", "D.S.T", "EXPLAIN SELECT * FROM t");
        assertNeeds("SELECT", "TABLE", "T", "D.S.T", "EXPLAIN USING TEXT SELECT a FROM (SELECT a FROM t)");
        assertNeeds("SELECT", "TABLE", "T", "D.S.T", "EXPLAIN CREATE TABLE x AS SELECT * FROM t");
        assertEquals("SQL access control error:\nInsufficient privileges to operate on view 'V'. Your primary role R1 "
            + "must have SELECT granted on TABLE D.S.V.", refusal("EXPLAIN SELECT * FROM v"));
        prepare("GRANT SELECT ON VIEW v TO ROLE r1");
        run("EXPLAIN SELECT * FROM v");
    }

    private String rows(final String sql) {
        final StringBuilder all = new StringBuilder("[");
        for (final Row row : query(sql).getRows()) {
            all.append(all.length() > 1 ? ", " : "").append(row.getValues());
        }
        return all.append(']').toString();
    }
}
