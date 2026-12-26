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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a statement answers a role over an object of a schema it may enter (live-verified). A role that holds no
 * privilege at all on the object, its own or a role's granted to it, reads what the statement says of an object that is
 * not there, in the statement's own spelling; one that holds another privilege reads which one it lacks. A schema's
 * owner and a holder of MANAGE GRANTS see no more than any other role. A tag, a schema and a database are never hidden.
 */
public class HiddenObjectRefusalTest extends UnprivilegedRoleTestSupport {

    private static final String[] OBJECTS = {
        "CREATE TABLE t (a INT)",
        "INSERT INTO t VALUES (1)",
        "CREATE TABLE \"low\" (a INT)",
        "CREATE SEQUENCE sq",
        "CREATE STAGE st",
        "CREATE FILE FORMAT ff TYPE = CSV",
        "CREATE VIEW v AS SELECT * FROM t",
        "CREATE STREAM strm ON TABLE t",
        "CREATE FUNCTION fn(x INT) RETURNS INT AS 'x'",
        "CREATE PROCEDURE pr() RETURNS INT LANGUAGE SQL AS 'BEGIN RETURN 1; END'",
        "CREATE TASK tk SCHEDULE = '60 MINUTE' AS SELECT 1",
        "CREATE MASKING POLICY mp AS (x INT) RETURNS INT -> x",
        "CREATE ROW ACCESS POLICY rap AS (x INT) RETURNS BOOLEAN -> TRUE",
        "CREATE TAG tg",
        "CREATE DYNAMIC TABLE dt TARGET_LAG = '1 day' WAREHOUSE = compute_wh AS SELECT a FROM t",
        "GRANT CREATE TABLE, CREATE VIEW, CREATE STREAM ON SCHEMA d.s TO ROLE r1",
    };

    /** A privilege on each object but "low", none of them the one a statement below asks for. */
    private static final String[] OTHER_PRIVILEGES = {
        "GRANT REFERENCES ON TABLE t TO ROLE r1",
        "GRANT REFERENCES ON VIEW v TO ROLE r1",
        "GRANT MONITOR ON DYNAMIC TABLE dt TO ROLE r1",
        "GRANT MONITOR ON TASK tk TO ROLE r1",
        "GRANT USAGE ON SEQUENCE sq TO ROLE r1",
        "GRANT USAGE ON FUNCTION fn(INT) TO ROLE r1",
        "GRANT USAGE ON PROCEDURE pr() TO ROLE r1",
        "GRANT READ ON STAGE st TO ROLE r1",
        "GRANT USAGE ON FILE FORMAT ff TO ROLE r1",
        "GRANT SELECT ON STREAM strm TO ROLE r1",
        "GRANT APPLY ON TAG tg TO ROLE r1",
        "GRANT APPLY ON MASKING POLICY mp TO ROLE r1",
        "GRANT APPLY ON ROW ACCESS POLICY rap TO ROLE r1",
    };

    /** A statement, and the noun, the kind of the grant and the name its refusal over a hidden object reads. */
    private static final String[][] HIDDEN = {
        {"SELECT * FROM t", "Object", "TABLE", "T"},
        {"SELECT * FROM d.s.t", "Object", "TABLE", "D.S.T"},
        {"SELECT * FROM \"low\"", "Object", "TABLE", "\"low\""},
        {"SELECT * FROM v", "Object", "TABLE", "V"},
        {"SELECT * FROM strm", "Object", "TABLE", "STRM"},
        {"SELECT * FROM dt", "Object", "TABLE", "DT"},
        {"INSERT INTO t VALUES (2)", "Table", "TABLE", "T"},
        {"UPDATE t SET a = 2", "Object", "TABLE", "T"},
        {"DELETE FROM t", "Object", "TABLE", "T"},
        {"MERGE INTO t USING (SELECT 1 x) s ON t.a = s.x WHEN MATCHED THEN DELETE", "Object", "TABLE", "T"},
        {"TRUNCATE TABLE t", "Table", "TABLE", "D.S.T"},
        {"ALTER TABLE t ADD COLUMN b INT", "Table", "TABLE", "D.S.T"},
        {"ALTER TABLE t SET COMMENT = 'x'", "Table", "TABLE", "D.S.T"},
        {"ALTER TABLE t RENAME TO t2", "Table", "TABLE", "D.S.T"},
        {"COMMENT ON TABLE t IS 'x'", "Table", "TABLE", "D.S.T"},
        {"COMMENT ON VIEW v IS 'x'", "View", "TABLE", "D.S.V"},
        {"COMMENT ON SEQUENCE sq IS 'x'", "Sequence", "SEQUENCE", "D.S.SQ"},
        {"DROP TABLE t", "Table", "TABLE", "D.S.T"},
        {"DROP VIEW v", "View", "TABLE", "D.S.V"},
        {"ALTER VIEW v SET COMMENT = 'x'", "View", "TABLE", "D.S.V"},
        {"DESCRIBE TABLE t", "Table", "TABLE", "T"},
        {"DESCRIBE VIEW v", "View", "TABLE", "V"},
        {"SELECT GET_DDL('TABLE', 't')", "Table", "TABLE", "T"},
        {"CREATE TABLE cl CLONE t", "Object", "TABLE", "T"},
        {"CREATE TABLE lk LIKE t", "Object", "TABLE", "T"},
        {"CREATE TABLE cs AS SELECT * FROM t", "Object", "TABLE", "T"},
        {"CREATE VIEW vv AS SELECT * FROM t", "Object", "TABLE", "D.S.T"},
        {"CREATE STREAM sn ON TABLE t", "Table", "TABLE", "T"},
        {"ALTER SEQUENCE sq SET INCREMENT = 2", "Sequence", "SEQUENCE", "D.S.SQ"},
        {"DROP SEQUENCE sq", "Sequence", "SEQUENCE", "D.S.SQ"},
        {"DESCRIBE SEQUENCE sq", "Sequence", "SEQUENCE", "D.S.SQ"},
        {"DROP FUNCTION fn(INT)", "Function", "FUNCTION", "D.S.FN"},
        {"DESCRIBE FUNCTION fn(INT)", "Function", "FUNCTION", "D.S.FN"},
        {"DROP PROCEDURE pr()", "Procedure", "PROCEDURE", "D.S.PR"},
        {"LIST @st", "Stage", "STAGE", "D.S.ST"},
        {"SELECT $1 FROM @st", "Stage", "STAGE", "D.S.ST"},
        {"ALTER STAGE st SET COMMENT = 'x'", "Stage", "STAGE", "D.S.ST"},
        {"DROP STAGE st", "Stage", "STAGE", "D.S.ST"},
        {"DESCRIBE STAGE st", "Stage", "STAGE", "D.S.ST"},
        {"SELECT $1 FROM @~ (FILE_FORMAT => 'ff')", "File format", "FILE FORMAT", "FF"},
        {"ALTER FILE FORMAT ff SET COMMENT = 'x'", "File format", "FILE FORMAT", "D.S.FF"},
        {"DROP FILE FORMAT ff", "File format", "FILE FORMAT", "D.S.FF"},
        {"ALTER TASK tk SUSPEND", "Task", "TASK", "D.S.TK"},
        {"DROP TASK tk", "Task", "TASK", "D.S.TK"},
        {"DESCRIBE TASK tk", "Task", "TASK", "D.S.TK"},
        {"ALTER DYNAMIC TABLE dt REFRESH", "Dynamic table", "TABLE", "D.S.DT"},
        {"DROP DYNAMIC TABLE dt", "Dynamic table", "TABLE", "D.S.DT"},
        {"DROP STREAM strm", "Stream", "STREAM", "D.S.STRM"},
        {"ALTER MASKING POLICY mp SET COMMENT = 'x'", "Masking policy", "POLICY", "D.S.MP"},
        {"DROP MASKING POLICY mp", "Masking policy", "POLICY", "D.S.MP"},
        {"DESCRIBE MASKING POLICY mp", "Masking policy", "POLICY", "D.S.MP"},
        {"DROP ROW ACCESS POLICY rap", "Row access policy", "POLICY", "D.S.RAP"},
        {"ALTER TABLE own MODIFY COLUMN a SET MASKING POLICY mp", "Masking policy", "POLICY", "D.S.MP"},
    };

    /**
     * A statement over an object the role holds another privilege on: the kind and the name its refusal opens with, and
     * the privilege, the kind and the name its hint ends with, or nulls where it gives none.
     */
    private static final String[][] LACKING = {
        {"COMMENT ON TABLE t IS 'x'", "table", "T", "OWNERSHIP", "TABLE", "D.S.T"},
        {"COMMENT ON SEQUENCE sq IS 'x'", "sequence", "SQ", null, null, null},
        {"COMMENT ON STAGE st IS 'x'", "stage", "ST", null, null, null},
        {"COMMENT ON FILE FORMAT ff IS 'x'", "file_format", "FF", null, null, null},
        {"SELECT * FROM t", "table", "T", "SELECT", "TABLE", "D.S.T"},
        {"SELECT * FROM d.s.t", "table", "T", "SELECT", "TABLE", "D.S.T"},
        {"SELECT * FROM v", "view", "V", "SELECT", "TABLE", "D.S.V"},
        {"SELECT * FROM strm", "source table", "T", "SELECT", "TABLE", "D.S.T"},
        {"SELECT * FROM dt", "dynamic table", "DT", "SELECT", "TABLE", "D.S.DT"},
        {"INSERT INTO t VALUES (2)", "table", "T", "INSERT", "TABLE", "D.S.T"},
        {"UPDATE t SET a = 2", "table", "T", "SELECT", "TABLE", "D.S.T"},
        {"DELETE FROM t", "table", "T", "SELECT", "TABLE", "D.S.T"},
        {"MERGE INTO t USING (SELECT 1 x) s ON t.a = s.x WHEN MATCHED THEN DELETE", "table", "T", "SELECT", "TABLE",
            "D.S.T"},
        {"TRUNCATE TABLE t", "table", "T", "TRUNCATE", "TABLE", "D.S.T"},
        {"ALTER TABLE t ADD COLUMN b INT", "table", "T", null, null, null},
        {"ALTER TABLE t SET COMMENT = 'x'", "table", "T", "OWNERSHIP", "TABLE", "D.S.T"},
        {"ALTER TABLE t RENAME TO t2", "table", "T", "OWNERSHIP", "TABLE", "D.S.T"},
        {"DROP TABLE t", "table", "T", "OWNERSHIP", "TABLE", "D.S.T"},
        {"DROP VIEW v", "view", "V", "OWNERSHIP", "TABLE", "D.S.V"},
        {"ALTER VIEW v SET COMMENT = 'x'", "view", "V", "OWNERSHIP", "TABLE", "D.S.V"},
        {"CREATE TABLE cl CLONE t", "table", "T", "SELECT", "TABLE", "D.S.T"},
        {"CREATE TABLE cs AS SELECT * FROM t", "table", "T", "SELECT", "TABLE", "D.S.T"},
        {"CREATE VIEW vv AS SELECT * FROM t", "table", "T", "SELECT", "TABLE", "D.S.T"},
        {"CREATE STREAM sn ON TABLE t", "table", "T", "SELECT", "TABLE", "D.S.T"},
        {"ALTER SEQUENCE sq SET INCREMENT = 2", "sequence", "SQ", null, null, null},
        {"DROP SEQUENCE sq", "sequence", "SQ", "OWNERSHIP", "SEQUENCE", "D.S.SQ"},
        {"DROP FUNCTION fn(INT)", "function", "FN", "OWNERSHIP", "FUNCTION", "D.S.FN(NUMBER)"},
        {"DROP PROCEDURE pr()", "procedure", "PR", "OWNERSHIP", "PROCEDURE", "D.S.PR()"},
        {"ALTER STAGE st SET COMMENT = 'x'", "stage", "ST", null, null, null},
        {"DROP STAGE st", "stage", "ST", "OWNERSHIP", "STAGE", "D.S.ST"},
        {"ALTER FILE FORMAT ff SET COMMENT = 'x'", "file_format", "FF", null, null, null},
        {"DROP FILE FORMAT ff", "file_format", "FF", "OWNERSHIP", "FILE FORMAT", "D.S.FF"},
        {"ALTER TASK tk SUSPEND", "task", "TK", "OPERATE", "TASK", "D.S.TK"},
        {"DROP TASK tk", "task", "TK", "OWNERSHIP", "TASK", "D.S.TK"},
        {"ALTER DYNAMIC TABLE dt REFRESH", "dynamic table", "DT", null, null, null},
        {"DROP DYNAMIC TABLE dt", "dynamic table", "DT", "OWNERSHIP", "TABLE", "D.S.DT"},
        {"DROP STREAM strm", "stream", "STRM", "OWNERSHIP", "STREAM", "D.S.STRM"},
        {"ALTER MASKING POLICY mp SET COMMENT = 'x'", "masking_policy", "MP", "OWNERSHIP", "POLICY", "D.S.MP"},
        {"DROP MASKING POLICY mp", "masking_policy", "MP", "OWNERSHIP", "POLICY", "D.S.MP"},
        {"DROP ROW ACCESS POLICY rap", "row_access_policy", "RAP", "OWNERSHIP", "POLICY", "D.S.RAP"},
    };

    @BeforeEach
    public void createObjects() {
        prepare(OBJECTS);
        run("CREATE TABLE own (a INT)");
    }

    /** What is never hidden is refused by the privilege it lacks, whatever else the role holds. */
    private void assertContainersAndTagsAreKnown() {
        assertNeeds("MODIFY", "TAG", "TG", "D.S.TG", "ALTER TAG tg SET COMMENT = 'x'");
        assertNeeds("OWNERSHIP", "TAG", "TG", "D.S.TG", "DROP TAG tg");
        assertNeeds("MODIFY", "SCHEMA", "S", "D.S", "ALTER SCHEMA d.s SET COMMENT = 'x'");
        assertNeeds("OWNERSHIP", "SCHEMA", "S", "D.S", "DROP SCHEMA d.s");
        assertNeeds("MODIFY", "DATABASE", "D", "D", "ALTER DATABASE d SET COMMENT = 'x'");
        assertNeeds("OWNERSHIP", "DATABASE", "D", "D", "DROP DATABASE d");
    }

    private void assertSequenceAndRoutinesAreUnknown() {
        assertEquals("SQL compilation error: error line 1 at position 7\ninvalid identifier 'SQ.NEXTVAL'",
            refusal("SELECT sq.NEXTVAL"));
        assertEquals("SQL compilation error:\nUnknown function FN.", refusal("SELECT fn(1)"));
    }

    @Test
    public void aRoleHoldingNothingOnAnObjectIsToldThereIsNone() {
        for (final String[] cell : HIDDEN) {
            assertHidden(cell[1], cell[2], cell[3], cell[0]);
        }
        assertSequenceAndRoutinesAreUnknown();
        assertEquals("SQL compilation error:\nUnknown function PR.", refusal("CALL pr()"));
        assertEquals("SQL compilation error: error line 1 at position 31\ninvalid identifier 'SQ.NEXTVAL'",
            refusal("CREATE TABLE d1 (a INT DEFAULT sq.NEXTVAL)"));
        assertNeeds("APPLY", "TAG", "TG", "D.S.TG", "ALTER TABLE own SET TAG tg = 'x'");
        assertContainersAndTagsAreKnown();
    }

    @Test
    public void aHiddenObjectReadsAsAnAbsentOne() {
        for (final String[] pair : new String[][] {
            {"SELECT * FROM t", "SELECT * FROM x"}, {"INSERT INTO t VALUES (2)", "INSERT INTO x VALUES (2)"},
            {"DROP TABLE t", "DROP TABLE x"}, {"ALTER TABLE t ADD COLUMN b INT", "ALTER TABLE x ADD COLUMN b INT"},
            {"CREATE VIEW vv AS SELECT * FROM t", "CREATE VIEW vv AS SELECT * FROM x"},
            {"DROP SEQUENCE sq", "DROP SEQUENCE x"}, {"LIST @st", "LIST @x"}, {"CALL pr()", "CALL x()"},
            {"SELECT fn(1)", "SELECT x(1)"},
        }) {
            assertEquals(refusal(pair[1]), refusal(pair[0]).replaceAll("\\b(T|SQ|ST|PR|FN)\\b(?=['.]|$)", "X"), pair[0]);
        }
    }

    @Test
    public void ifExistsForgivesAHiddenObject() {
        run("DROP TABLE IF EXISTS t", "DROP VIEW IF EXISTS v", "DROP SEQUENCE IF EXISTS sq",
            "DROP FUNCTION IF EXISTS fn(INT)", "ALTER TABLE IF EXISTS t ADD COLUMN b INT", "TRUNCATE TABLE IF EXISTS t",
            "COMMENT IF EXISTS ON TABLE t IS 'x'");
        asSystem();
        assertEquals("1", scalar("SELECT COUNT(*) FROM t"));
        assertEquals("1", scalar("SELECT fn(1)"));
    }

    @Test
    public void aRoleHoldingAnotherPrivilegeIsToldWhichOneItLacks() {
        prepare(OTHER_PRIVILEGES);
        for (final String[] cell : LACKING) {
            if (cell[3] == null) {
                assertEquals("SQL access control error:\nInsufficient privileges to operate on " + cell[1] + " '" + cell[2]
                    + "'.", refusal(cell[0]), cell[0]);
            } else {
                assertNeeds(cell[3], cell[1].toUpperCase(Locale.ROOT), cell[4], cell[2], cell[5], cell[0]);
            }
        }
        assertHidden("Object", "TABLE", "\"low\"", "SELECT * FROM \"low\"");
        assertContainersAndTagsAreKnown();
    }

    @Test
    public void anyPrivilegeReadsWhatAsksForNoneOfItsOwn() {
        prepare(OTHER_PRIVILEGES);
        assertEquals("1", scalar("SELECT sq.NEXTVAL"));
        assertEquals("1", scalar("SELECT fn(1)"));
        assertEquals("1", scalar("CALL pr()"));
        assertEquals("A", scalar("DESCRIBE TABLE t"));
        assertEquals("A", scalar("DESCRIBE VIEW v"));
        assertEquals("signature", scalar("DESCRIBE FUNCTION fn(INT)"));
        assertEquals("MP", scalar("DESCRIBE MASKING POLICY mp"));
        run("LIST @st", "SELECT $1 FROM @st", "SELECT $1 FROM @~/none/ (FILE_FORMAT => 'ff')", "DESCRIBE STAGE st",
            "DESCRIBE SEQUENCE sq", "DESCRIBE TASK tk", "ALTER TABLE own MODIFY COLUMN a SET MASKING POLICY mp",
            "ALTER TABLE own SET TAG tg = 'x'");
    }

    @Test
    public void aPrivilegeOfARoleGrantedToItMakesAnObjectKnown() {
        prepare("CREATE ROLE below", "GRANT REFERENCES ON TABLE t TO ROLE below", "GRANT ROLE below TO ROLE r1");
        assertNeeds("SELECT", "TABLE", "T", "D.S.T", "SELECT * FROM t");
    }

    @Test
    public void owningTheSchemaMakesNothingKnown() {
        prepare("GRANT OWNERSHIP ON SCHEMA d.s TO ROLE r1 REVOKE CURRENT GRANTS");
        assertHidden("Object", "TABLE", "T", "SELECT * FROM t");
        assertSequenceAndRoutinesAreUnknown();
        assertHidden("Table", "TABLE", "D.S.T", "ALTER TABLE t SET COMMENT = 'x'");
        assertHidden("Table", "TABLE", "D.S.T", "DROP TABLE t");
        assertHidden("Sequence", "SEQUENCE", "D.S.SQ", "DROP SEQUENCE sq");
        assertEquals(0, query("SHOW TABLES LIKE 'T'").getRows().size());
    }

    @Test
    public void manageGrantsMakesNothingKnown() {
        prepare("GRANT MANAGE GRANTS ON ACCOUNT TO ROLE r1");
        assertHidden("Object", "TABLE", "T", "SELECT * FROM t");
        assertSequenceAndRoutinesAreUnknown();
        assertHidden("Object", "TABLE", "\"low\"", "SELECT * FROM \"low\"");
    }

    @Test
    public void aRoleOutsideTheContainersIsToldThereIsNoDatabase() {
        asSystem();
        run("CREATE ROLE r2", "GRANT ROLE r2 TO USER u", "GRANT SELECT ON TABLE t TO ROLE r2");
        as("R2");
        final String noDatabase = "SQL compilation error:\nDatabase 'D' does not exist or not authorized. Your primary "
            + "role R2 must have USAGE or any other privilege granted on DATABASE D.";
        assertEquals(noDatabase, refusal("SELECT * FROM d.s.t"));
        assertEquals(noDatabase, refusal("DROP TABLE d.s.t"));
        assertEquals("SQL compilation error: error line 1 at position 7\ninvalid identifier 'D.S.SQ.NEXTVAL'",
            refusal("SELECT d.s.sq.NEXTVAL"));
    }

    @Test
    public void aHiddenTableFunctionIsUnknown() {
        prepare("CREATE FUNCTION tf() RETURNS TABLE (x INT) AS 'SELECT 1'");
        for (final String sql : new String[] {"SELECT * FROM TABLE(tf())", "SELECT * FROM own, TABLE(tf())",
            "SELECT * FROM own, LATERAL tf()"}) {
            assertEquals("SQL compilation error:\nUnknown table function TF", refusal(sql), sql);
        }
        assertEquals("SQL compilation error:\nUnknown user-defined table function D.S.TF",
            refusal("SELECT * FROM TABLE(d.s.tf())"));
        prepare("CREATE VIEW vtf AS SELECT * FROM TABLE(tf())", "GRANT SELECT ON VIEW vtf TO ROLE r1");
        assertEquals("1", scalar("SELECT x FROM vtf"));
        prepare("GRANT USAGE ON FUNCTION tf() TO ROLE r1");
        assertEquals("1", scalar("SELECT x FROM TABLE(tf())"));
    }

    @Test
    public void aStreamJoinedToOtherRelationsAsksSelectOnItsTable() {
        prepare("GRANT SELECT ON STREAM strm TO ROLE r1");
        assertEquals("Base table 'D.S.T' dropped, cannot read from stream 'STRM' in line 1 position 23.",
            refusal("SELECT * FROM own JOIN strm ON TRUE"));
        assertEquals("Base table 'D.S.T' dropped, cannot read from stream 'STRM' in line 1 position 26.",
            refusal("SELECT COUNT(*) FROM own, strm"));
        prepare("GRANT SELECT ON TABLE t TO ROLE r1");
        assertEquals("0", scalar("SELECT COUNT(*) FROM own JOIN strm ON TRUE"));
    }
}
