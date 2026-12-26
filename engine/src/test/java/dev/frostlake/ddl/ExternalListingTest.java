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

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.query.MeasuredCellsTestSupport;
import dev.frostlake.storage.Row;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * CREATE EXTERNAL LISTING, ALTER, DROP, SHOW and DESCRIBE LISTING: a listing is kept with its manifest and moves
 * between its states as documented.
 */
public class ExternalListingTest extends MeasuredCellsTestSupport {

    private static final String DONE = "Statement executed successfully.";
    private static final String REFUSED = "REFUSED SQL compilation error: | ";
    private static final String PRIVATE = "$$\n# offered to two accounts\ntitle: \"MyListing\"\nsubtitle: Sub title\n"
        + "description: |\n  first line\n  second line\nlisting_terms:\n  type: 'OFFLINE'\ntargets:\n"
        + "  accounts: [\"Org1.Acc1\", Org2.Acc2]\nusage_examples:\n  - title: one\n    query: \"select *\"\n$$";
    private static final String PUBLIC = "$$\ntitle: Open\ntargets:\n  regions:\n  - PUBLIC.AWS_US_EAST_1\n$$";
    private static final String LISTED = "SHOW LISTINGS LIKE 'LS_A' ->> SELECT \"name\", \"title\", \"state\","
        + " \"review_state\", \"target_accounts\", \"regions\", \"is_targeted\", \"comment\" FROM $1";

    @TempDir
    private Path directory;

    @BeforeEach
    public void aShare() {
        Assumptions.assumeFalse(isLiveSnowflake(), "the account's listings are not altered");
        engine.execute("USE ROLE ACCOUNTADMIN");
        engine.execute("CREATE SHARE ls_sh");
    }

    @AfterEach
    public void dropThem() {
        if (!isLiveSnowflake()) {
            engine.execute("USE ROLE ACCOUNTADMIN");
            engine.execute("ALTER LISTING IF EXISTS ls_a UNPUBLISH");
            engine.execute("DROP LISTING IF EXISTS ls_a");
            engine.execute("DROP LISTING IF EXISTS ls_b");
            engine.execute("DROP SHARE IF EXISTS ls_sh");
        }
    }

    @Test
    public void aListingThatTargetsAccountsIsPublishedAndUnpublished() {
        assertAnswer("Listing LS_A successfully created.", "CREATE EXTERNAL LISTING ls_a SHARE ls_sh AS " + PRIVATE
            + " COMMENT = 'c'");
        assertEngineAnswer("LS_A|MyListing|PUBLISHED|null|Org1.Acc1,Org2.Acc2|null|true|c", LISTED);
        assertAnswer(REFUSED + "Listing LS_A is PUBLISHED: it is unpublished before it is dropped.",
            "DROP LISTING ls_a");
        assertAnswer(REFUSED + "Listing LS_A is PUBLISHED: a listing is renamed in state DRAFT only.",
            "ALTER LISTING ls_a RENAME TO ls_b");
        assertAnswer(DONE, "ALTER LISTING ls_a SET COMMENT = 'd'");
        assertAnswer(DONE, "ALTER LISTING ls_a UNPUBLISH");
        assertAnswer(DONE, "ALTER LISTING ls_a UNPUBLISH");
        assertEngineAnswer("LS_A|MyListing|UNPUBLISHED|null|Org1.Acc1,Org2.Acc2|null|true|d", LISTED);
        assertAnswer(DONE, "ALTER LISTING ls_a PUBLISH");
        assertAnswer(DONE, "ALTER LISTING ls_a UNSET COMMENT");
        assertEngineAnswer("LS_A|MyListing|PUBLISHED|null|Org1.Acc1,Org2.Acc2|null|true|null", LISTED);
        assertAnswer(DONE, "ALTER LISTING ls_a UNPUBLISH");
        assertAnswer("LS_A successfully dropped.", "DROP LISTING ls_a");
        assertEngineAnswer("", LISTED);
    }

    @Test
    public void aDraftStandsBesideThePublishedRevision() {
        engine.execute("CREATE EXTERNAL LISTING ls_a SHARE ls_sh AS " + PRIVATE);
        assertAnswer(DONE, "ALTER LISTING ls_a AS " + PRIVATE.replace("MyListing", "Next") + " PUBLISH = FALSE"
            + " REVIEW = FALSE COMMENT = 'n'");
        final String read = " ->> SELECT \"title\", \"revisions\", \"state\", \"share\", \"is_share\" FROM $1";
        assertEngineAnswer("MyListing|DRAFT,PUBLISHED|PUBLISHED|LS_SH|true", "DESCRIBE LISTING ls_a" + read);
        assertEngineAnswer("MyListing|DRAFT,PUBLISHED|PUBLISHED|LS_SH|true",
            "DESC LISTING ls_a REVISION = PUBLISHED" + read);
        assertEngineAnswer("Next|DRAFT,PUBLISHED|PUBLISHED|LS_SH|true", "DESC LISTING ls_a REVISION = DRAFT" + read);
        assertAnswer(DONE, "ALTER LISTING ls_a PUBLISH");
        assertEngineAnswer("Next|PUBLISHED|PUBLISHED|LS_SH|true", "DESCRIBE LISTING ls_a" + read);
        assertAnswer(REFUSED + "invalid value 'LAST' for property 'REVISION'",
            "DESCRIBE LISTING ls_a REVISION = LAST");
    }

    @Test
    public void describeReadsTheManifest() {
        engine.execute("CREATE EXTERNAL LISTING ls_a SHARE ls_sh AS " + PRIVATE);
        assertEngineAnswer("Sub title|first line|{ | \"type\" : \"OFFLINE\" | }|[ | { | \"title\" : \"one\", |"
            + " \"query\" : \"select *\" | } | ]|EXTERNAL", "DESCRIBE LISTING ls_a ->> SELECT \"subtitle\","
            + " SPLIT_PART(\"description\", CHR(10), 1), \"listing_terms\", \"usage_examples\", \"distribution\""
            + " FROM $1");
    }

    @Test
    public void aListingOfTheMarketplaceWaitsForItsReview() {
        assertAnswer("Listing LS_A successfully created.", "CREATE EXTERNAL LISTING ls_a AS " + PUBLIC
            + " PUBLISH = FALSE REVIEW = FALSE");
        assertEngineAnswer("LS_A|Open|DRAFT|UNSENT||PUBLIC.AWS_US_EAST_1|false|null", LISTED);
        assertAnswer(REFUSED + "Listing LS_A targets no account, and is published on the marketplace once a review"
            + " approves it.", "ALTER LISTING ls_a PUBLISH");
        assertAnswer(DONE, "ALTER LISTING ls_a REVIEW");
        assertEngineAnswer("LS_A|Open|DRAFT|PENDING||PUBLIC.AWS_US_EAST_1|false|null", LISTED);
        assertAnswer(DONE, "ALTER LISTING ls_a RENAME TO ls_b");
        assertEngineAnswer("LS_B", "SHOW LISTINGS STARTS WITH 'LS_' LIMIT 1 FROM 'LS_A' ->> SELECT \"name\" FROM $1");
        assertAnswer("LS_B successfully dropped.", "DROP LISTING ls_b");
    }

    @Test
    public void anAccountsObjectIsChangedWithoutACurrentDatabase() {
        final DatabaseEngine bare = new DatabaseEngine();
        try {
            bare.execute("USE ROLE ACCOUNTADMIN");
            bare.execute("CREATE EXTERNAL LISTING ls_a AS 'title: x' PUBLISH = FALSE");
            bare.execute("ALTER LISTING ls_a SET COMMENT = 'c'");
            bare.execute("CREATE CONNECTION ls_c");
            bare.execute("ALTER CONNECTION ls_c SET COMMENT = 'c'");
            assertEquals("[c]\n", rows(bare, "SHOW LISTINGS ->> SELECT \"comment\" FROM $1"));
            assertEquals("[c]\n", rows(bare, "SHOW CONNECTIONS ->> SELECT \"comment\" FROM $1"));
        } finally {
            bare.shutdown();
        }
    }

    @Test
    public void whatIsNoListingIsRefused() {
        assertAnswer(REFUSED + "A listing cannot be created or altered with PUBLISH = TRUE and REVIEW = FALSE.",
            "CREATE EXTERNAL LISTING ls_a SHARE ls_sh AS " + PRIVATE + " REVIEW = FALSE");
        assertAnswer(REFUSED + "Invalid listing manifest: a title is required.",
            "CREATE EXTERNAL LISTING ls_a SHARE ls_sh AS 'subtitle: x'");
        assertAnswer(REFUSED + "Invalid listing manifest: a comma or a closing bracket is due at line 2.",
            "CREATE EXTERNAL LISTING ls_a SHARE ls_sh AS $$title: x\ntargets: {accounts: [a$$");
        assertAnswer(REFUSED + "Invalid listing manifest: wrong indentation at line 2.",
            "CREATE EXTERNAL LISTING ls_a SHARE ls_sh AS $$title: x\n  subtitle: y$$");
        assertAnswer(REFUSED + "Share '\"<ACCOUNT>.NO_SHARE\"' does not exist or not authorized. Your primary role"
            + " <ROLE> must have at least one privilege granted on SHARE \"<ACCOUNT>.NO_SHARE\".",
            "CREATE EXTERNAL LISTING ls_a SHARE no_share AS " + PRIVATE);
        assertAnswer(REFUSED + "syntax error line 1 at position 16 unexpected 'LIST'.",
            "CREATE EXTERNAL LIST ls_a AS 'title: x'");
        engine.execute("CREATE EXTERNAL LISTING ls_a AS 'title: x' PUBLISH = FALSE");
        assertAnswer(REFUSED + "Object 'LS_A' already exists.", "CREATE EXTERNAL LISTING ls_a AS 'title: x'");
        assertAnswer("LS_A already exists, statement succeeded.",
            "CREATE EXTERNAL LISTING IF NOT EXISTS ls_a AS 'title: x'");
        assertAnswer(REFUSED + "syntax error line 1 at position 19 unexpected 'RETIRE'.", "ALTER LISTING ls_a RETIRE");
        engine.execute("USE SECONDARY ROLES NONE");
        engine.execute("USE ROLE PUBLIC");
        assertEngineAnswer("", LISTED);
        assertAnswer("REFUSED SQL access control error: | Insufficient privileges to operate on account 'ABC12345'.",
            "CREATE EXTERNAL LISTING ls_b AS 'title: x' PUBLISH = FALSE");
    }

    @Test
    public void aListingComesBackFromASnapshotAndFromTheLog() throws Exception {
        for (final String wal : new String[] {"false", "true"}) {
            final Path data = directory.resolve("wal-" + wal);
            Files.createDirectories(data.resolve("stages"));
            final DatabaseEngine first = open(data, wal);
            first.execute("USE ROLE ACCOUNTADMIN");
            first.execute("CREATE SHARE ls_sh");
            first.execute("CREATE EXTERNAL LISTING ls_a SHARE ls_sh AS " + PRIVATE + " COMMENT = 'c'");
            first.execute("ALTER LISTING ls_a AS 'title: Next' PUBLISH = FALSE");
            final String shown = rows(first, "SHOW LISTINGS");
            final String draft = rows(first, "DESCRIBE LISTING ls_a REVISION = DRAFT");
            first.shutdown();
            final DatabaseEngine second = open(data, wal);
            try {
                second.execute("USE ROLE ACCOUNTADMIN");
                assertEquals(shown, rows(second, "SHOW LISTINGS"), "wal " + wal);
                assertEquals(draft, rows(second, "DESCRIBE LISTING ls_a REVISION = DRAFT"), "wal " + wal);
            } finally {
                second.shutdown();
            }
        }
    }

    private static DatabaseEngine open(final Path data, final String wal) {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_PERSISTENCE_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_PERSISTENCE_DIRECTORY, data.toString());
        config.setProperty(EngineConfig.PROP_PERSISTENCE_AUTO_SAVE, "false");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, wal);
        return new DatabaseEngine(config);
    }

    private static String rows(final DatabaseEngine engine, final String sql) {
        final StringBuilder out = new StringBuilder();
        for (final Row row : engine.execute(sql).getResultSets().get(0).getRows()) {
            out.append(row.getValues()).append('\n');
        }
        return out.toString();
    }
}
