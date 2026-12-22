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

import org.junit.jupiter.api.Test;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A relation is read with SELECT on it however the statement names it: in FROM, through IDENTIFIER() and as a table
 * literal. A stream so named asks SELECT on what it tracks too. A stage's directory table and INFER_SCHEMA ask READ on
 * the stage, and an unload asks SELECT on the table it writes out. A role with no privilege on the object is told
 * that it is not there; one that holds another is told which privilege it lacks.
 */
public class NamedSourceReadPrivilegeTest extends UnprivilegedRoleTestSupport {

    /** How a statement names the relation it reads, the name left open. */
    private static final String[] FORMS = {"SELECT a FROM %s", "SELECT a FROM IDENTIFIER('%s')",
        "SELECT a FROM TABLE('%s')"};

    /** The relation, the kind its grants name, the kind a refusal names and a privilege that is not SELECT. */
    private static final String[][] RELATIONS = {
        {"t", "TABLE", "table", "REFERENCES"},
        {"v", "VIEW", "view", "REFERENCES"},
        {"mv", "MATERIALIZED VIEW", "materialized_view", "REFERENCES"},
        {"dt", "DYNAMIC TABLE", "dynamic table", "MONITOR"},
    };

    private static String read(final String form, final String name) {
        return String.format(Locale.ROOT, form, name);
    }

    private void assertUnknown(final String name, final String sql) {
        assertHidden("Object", "TABLE", name, sql);
    }

    private void assertNeedsSelect(final String kind, final String name, final String sql) {
        assertEquals("SQL access control error:\nInsufficient privileges to operate on " + kind + " '" + name
            + "'. Your primary role R1 must have SELECT granted on TABLE D.S." + name + ".", refusal(sql), sql);
    }

    private void relations() {
        prepare("CREATE TABLE t (a INT)", "INSERT INTO t VALUES (1)", "CREATE VIEW v AS SELECT a FROM t",
            "CREATE MATERIALIZED VIEW mv AS SELECT a FROM t",
            "CREATE DYNAMIC TABLE dt TARGET_LAG = '1 minute' WAREHOUSE = compute_wh AS SELECT a FROM t",
            "CREATE STREAM st ON TABLE t", "CREATE STREAM sv ON VIEW v");
    }

    @Test
    public void aRelationIsReadWithSelectHoweverItIsNamed() {
        relations();
        for (final String[] relation : RELATIONS) {
            final String name = relation[0].toUpperCase(Locale.ROOT);
            for (final String form : FORMS) {
                assertUnknown(name, read(form, relation[0]));
            }
            prepare("GRANT " + relation[3] + " ON " + relation[1] + " " + relation[0] + " TO ROLE r1");
            for (final String form : FORMS) {
                assertNeedsSelect(relation[2], name, read(form, relation[0]));
            }
            prepare("GRANT SELECT ON " + relation[1] + " " + relation[0] + " TO ROLE r1");
            for (final String form : FORMS) {
                assertEquals("1", scalar(read(form, relation[0])), form + " " + relation[0]);
            }
        }
    }

    @Test
    public void aViewTheRoleHoldsNothingOnIsNotThereWhateverItsBodyWouldAnswer() {
        prepare("CREATE TABLE gone (a INT)", "CREATE VIEW broken AS SELECT a FROM gone", "DROP TABLE gone");
        for (final String form : FORMS) {
            assertUnknown("BROKEN", read(form, "broken"));
        }
        prepare("GRANT SELECT ON VIEW broken TO ROLE r1");
        for (final String form : FORMS) {
            assertEquals("SQL compilation error:\nFailure during expansion of view 'BROKEN': SQL compilation error:\n"
                + "Object 'D.S.GONE' does not exist or not authorized. Your primary role R1 must have at least one "
                + "privilege granted on TABLE D.S.GONE.", refusal(read(form, "broken")), form);
        }
    }

    @Test
    public void aStreamIsReadWithSelectOnItAndOnTheTableItTracks() {
        relations();
        prepare("INSERT INTO t VALUES (1)");
        for (final String form : FORMS) {
            assertUnknown("ST", read(form, "st"));
        }
        // The table is named as the stream's source to a role that reads the stream, whatever it holds on the table.
        prepare("GRANT SELECT ON STREAM st TO ROLE r1");
        for (final String form : FORMS) {
            assertNeedsSelect("source table", "T", read(form, "st"));
        }
        prepare("GRANT REFERENCES ON TABLE t TO ROLE r1");
        for (final String form : FORMS) {
            assertNeedsSelect("source table", "T", read(form, "st"));
        }
        prepare("GRANT SELECT ON TABLE t TO ROLE r1");
        for (final String form : FORMS) {
            assertEquals("1", scalar(read(form, "st")), form);
        }
    }

    @Test
    public void aStreamOnAViewIsReadWithSelectOnTheViewToo() {
        relations();
        prepare("INSERT INTO t VALUES (1)", "GRANT SELECT ON STREAM sv TO ROLE r1");
        for (final String form : FORMS) {
            assertUnknown("V", read(form, "sv"));
        }
        prepare("GRANT REFERENCES ON VIEW v TO ROLE r1");
        for (final String form : FORMS) {
            assertNeedsSelect("view", "V", read(form, "sv"));
        }
        prepare("GRANT SELECT ON VIEW v TO ROLE r1");
        for (final String form : FORMS) {
            assertEquals("1", scalar(read(form, "sv")), form);
        }
    }

    @Test
    public void aStagesDirectoryTableAsksRead() {
        prepare("CREATE STAGE stg DIRECTORY = (ENABLE = TRUE)");
        final String sql = "SELECT COUNT(*) FROM DIRECTORY(@stg)";
        assertEquals("SQL compilation error: Stage '@stg' provided to the function 'DIRECTORY' does not exist or is "
            + "not authorized.", refusal(sql));
        prepare("GRANT WRITE ON STAGE stg TO ROLE r1");
        assertNeeds("READ", "STAGE", "STG", "D.S.STG", sql);
        prepare("GRANT READ ON STAGE stg TO ROLE r1");
        assertEquals("0", scalar(sql));
    }

    @Test
    public void anUnloadAsksSelectOnItsTableAndInferringASchemaReadOnItsStage() {
        prepare("CREATE TABLE t (a INT)", "INSERT INTO t VALUES (1)", "CREATE STAGE stg",
            "CREATE FILE FORMAT ff TYPE = CSV", "GRANT USAGE ON FILE FORMAT ff TO ROLE r1");
        final String unload = "COPY INTO @stg/out FROM t";
        final String infer = "SELECT COLUMN_NAME FROM TABLE(INFER_SCHEMA(LOCATION => '@stg', FILE_FORMAT => 'ff'))";
        assertHidden("Stage", "STAGE", "D.S.STG", unload);
        assertHidden("Stage", "STAGE", "D.S.STG", infer);
        prepare("GRANT WRITE ON STAGE stg TO ROLE r1");
        assertUnknown("T", unload);
        assertNeeds("READ", "STAGE", "STG", "D.S.STG", infer);
        prepare("GRANT REFERENCES ON TABLE t TO ROLE r1");
        assertNeedsSelect("table", "T", unload);
        prepare("GRANT SELECT ON TABLE t TO ROLE r1", "GRANT READ ON STAGE stg TO ROLE r1");
        assertEquals("1", scalar(unload));
        assertEquals("c1", scalar(infer));
    }
}
