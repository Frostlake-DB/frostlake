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
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A primary database that refers to what a copy of it cannot hold refuses the refresh, as the documentation of
 * database replication lists it - a foreign key, a column default's sequence, a policy, a tag or a stream's table in
 * another database, a stream whose table is gone - and a view that reads another database by name does not. The
 * secondary database keeps what its last refresh gave it.
 */
public class ReplicaDanglingReferencesTest {

    private static final String SENTENCE = "Dangling references in the snapshot. Correct the errors before refreshing"
        + " again. The following references are missing (referred entity <- [referring entities]):";

    private ReplicaTestAccount primary;
    private ReplicaTestAccount secondary;

    @BeforeEach
    public void start() {
        primary = ReplicaTestAccount.open("PRIM", false);
        secondary = ReplicaTestAccount.open("SEC", false);
        primary.run("CREATE DATABASE elsewhere", "USE SCHEMA elsewhere.public",
            "CREATE TABLE far (id INT PRIMARY KEY)", "INSERT INTO far VALUES (9)",
            "CREATE SEQUENCE far_seq", "CREATE TAG far_tag",
            "CREATE MASKING POLICY far_mask AS (val VARCHAR) RETURNS VARCHAR -> '***'",
            "CREATE DATABASE src", "USE SCHEMA src.public",
            "CREATE TABLE t (id INT)", "INSERT INTO t VALUES (1)");
        secondary.replicate("src", primary, "src");
        secondary.refresh("SRC", primary, "SRC");
    }

    @AfterEach
    public void stop() {
        primary.close();
        secondary.close();
    }

    /** The refusal of a refresh from the primary as it stands; the secondary still holds the first refresh. */
    private String refused() {
        primary.run("INSERT INTO src.public.t VALUES (2)");
        final IllegalStateException refusal = assertThrows(IllegalStateException.class,
            new Executable() {
                @Override
                public void execute() {
                    secondary.refresh("SRC", primary, "SRC");
                }
            });
        assertEquals("1", secondary.say("SELECT id FROM src.public.t ORDER BY 1"));
        assertEquals("T", secondary.say("SELECT table_name FROM src.information_schema.tables"
            + " WHERE table_schema = 'PUBLIC' ORDER BY 1"));
        return refusal.getMessage();
    }

    @Test
    public void aForeignKeyOnATableOfAnotherDatabaseRefusesTheRefresh() {
        primary.run("CREATE TABLE src.public.child (id INT, far_id INT REFERENCES elsewhere.public.far (id))");
        assertEquals(SENTENCE + " TABLE ELSEWHERE.PUBLIC.FAR <- [TABLE SRC.PUBLIC.CHILD]", refused());
    }

    @Test
    public void aForeignKeyATableOfAnotherDatabaseHoldsOnOneOfItsTablesRefusesTheRefresh() {
        primary.run("CREATE TABLE src.public.parent (id INT PRIMARY KEY)",
            "CREATE TABLE elsewhere.public.pointing (id INT, pid INT REFERENCES src.public.parent (id))");
        assertEquals(SENTENCE + " TABLE SRC.PUBLIC.PARENT <- [TABLE ELSEWHERE.PUBLIC.POINTING]", refused());
    }

    @Test
    public void aColumnDefaultThatDrawsFromASequenceOfAnotherDatabaseRefusesTheRefresh() {
        primary.run("CREATE TABLE src.public.numbered (id INT DEFAULT elsewhere.public.far_seq.NEXTVAL)");
        assertEquals(SENTENCE + " SEQUENCE ELSEWHERE.PUBLIC.FAR_SEQ <- [TABLE SRC.PUBLIC.NUMBERED]", refused());
    }

    @Test
    public void aMaskingPolicyOfAnotherDatabaseRefusesTheRefresh() {
        primary.run("CREATE TABLE src.public.masked (name VARCHAR MASKING POLICY elsewhere.public.far_mask)");
        assertEquals(SENTENCE + " POLICY ELSEWHERE.PUBLIC.FAR_MASK <- [TABLE SRC.PUBLIC.MASKED]", refused());
    }

    @Test
    public void aTagOfAnotherDatabaseRefusesTheRefresh() {
        primary.run("ALTER TABLE src.public.t SET TAG elsewhere.public.far_tag = 'x'");
        final String refusal = refused();
        assertEquals(SENTENCE + " TAG <ID> <- [TABLE SRC.PUBLIC.T]",
            refusal.replaceAll("TAG#[0-9A-F-]+", "<ID>"));
    }

    @Test
    public void aStreamOnATableOfAnotherDatabaseRefusesTheRefresh() {
        primary.run("CREATE STREAM src.public.far_stream ON TABLE elsewhere.public.far");
        assertEquals(SENTENCE + " TABLE ELSEWHERE.PUBLIC.FAR <- [STREAM SRC.PUBLIC.FAR_STREAM]", refused());
    }

    @Test
    public void aStreamWhoseTableWasDroppedRefusesTheRefresh() {
        primary.run("CREATE TABLE src.public.gone (id INT)", "CREATE STREAM src.public.orphan ON TABLE src.public.gone",
            "DROP TABLE src.public.gone");
        assertEquals(SENTENCE + " TABLE SRC.PUBLIC.GONE <- [STREAM SRC.PUBLIC.ORPHAN]", refused());
    }

    @Test
    public void aStreamOnAStageRefusesTheRefreshBecauseStagesStayBehind() {
        primary.run("CREATE STAGE src.public.st DIRECTORY = (ENABLE = TRUE)",
            "CREATE STREAM src.public.files ON STAGE src.public.st");
        assertEquals(SENTENCE + " STAGE SRC.PUBLIC.ST <- [STREAM SRC.PUBLIC.FILES]", refused());
    }

    @Test
    public void aPasswordPolicyOfTheDatabaseSetOnTheAccountRefusesTheRefresh() {
        primary.run("CREATE PASSWORD POLICY src.public.pp PASSWORD_MIN_LENGTH = 10",
            "ALTER ACCOUNT SET PASSWORD POLICY src.public.pp");
        assertEquals(SENTENCE + " POLICY SRC.PUBLIC.PP <- [ACCOUNT]", refused());
    }

    @Test
    public void aColumnDefaultThatDrawsFromASequenceOfAnotherSchemaOfTheDatabaseArrivesBound() {
        primary.run("CREATE SCHEMA src.seqs", "CREATE SEQUENCE src.seqs.ids START = 40",
            "CREATE TABLE src.public.numbered (id INT DEFAULT src.seqs.ids.NEXTVAL, v VARCHAR)",
            "INSERT INTO src.public.numbered (v) VALUES ('a')");
        secondary.refresh("SRC", primary, "SRC");
        secondary.assertEngineAnswer("40|a", "SELECT id, v FROM src.public.numbered");
        secondary.assertEngineAnswer("""
            create or replace TABLE NUMBERED (
            \tID NUMBER(38,0) DEFAULT SRC.SEQS.IDS.NEXTVAL,
            \tV VARCHAR(16777216)
            );""", "SELECT GET_DDL('table', 'src.public.numbered')");
    }

    @Test
    public void aPermanentTableATemporaryOneHidesArrivesAsTheTableOfItsName() {
        primary.run("CREATE TABLE src.public.both (kind VARCHAR)", "INSERT INTO src.public.both VALUES ('permanent')",
            "CREATE TEMPORARY TABLE src.public.both (kind VARCHAR)",
            "INSERT INTO src.public.both VALUES ('temporary')");
        assertEquals("temporary", primary.say("SELECT kind FROM src.public.both"));
        secondary.refresh("SRC", primary, "SRC");
        secondary.assertEngineAnswer("permanent", "SELECT kind FROM src.public.both");
        secondary.assertEngineAnswer("NO",
            "SELECT is_temporary FROM src.information_schema.tables WHERE table_name = 'BOTH'");
    }

    @Test
    public void aViewThatReadsAnotherDatabaseArrivesAndFailsWhereThatDatabaseIsMissing() {
        primary.run("CREATE VIEW src.public.far_view AS SELECT id FROM elsewhere.public.far");
        secondary.refresh("SRC", primary, "SRC");
        secondary.assertEngineAnswer("FAR_VIEW", "SELECT table_name FROM src.information_schema.views"
            + " WHERE table_schema = 'PUBLIC'");
        secondary.assertEngineAnswer("REFUSED SQL compilation error:\nFailure during expansion of view 'FAR_VIEW': SQL compilation error:\nDatabase"
            + " 'ELSEWHERE' does not exist or not authorized. Your primary role SYSADMIN must have USAGE or any other"
            + " privilege granted on DATABASE ELSEWHERE.", "SELECT id FROM src.public.far_view");
    }

    @Test
    public void theRefreshGoesThroughOnceTheReferenceIsGone() {
        primary.run("CREATE STREAM src.public.far_stream ON TABLE elsewhere.public.far");
        refused();
        primary.run("DROP STREAM src.public.far_stream");
        secondary.refresh("SRC", primary, "SRC");
        assertEquals("1 ;; 2", secondary.say("SELECT id FROM src.public.t ORDER BY 1"));
    }
}
