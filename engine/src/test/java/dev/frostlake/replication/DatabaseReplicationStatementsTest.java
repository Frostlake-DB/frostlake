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

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.metastore.model.Database;

import java.util.Arrays;
import java.util.Locale;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Database replication between two accounts of one process: a primary is enabled for accounts and disabled again,
 * a secondary database is created of it in the other account, and both accounts list what takes part. The primary's
 * account answers whether a database is there and allows the account that asks. A refresh reads, finds its primary
 * and is refused where the copy of the primary's state would be taken.
 *
 * <p>The statements are the documented ones and the listing's columns and the way a primary's row spells its
 * accounts follow the documentation's example; every sentence of a refusal and every other cell is the engine's.
 */
public class DatabaseReplicationStatementsTest {

    private static final String PRIMARY_ROW =
        "AWS_US_EAST_1|<TS>|ACC1|SALES||true|ORG1.ACC1.SALES|ORG1.ACC2, ORG1.ACC1|ORG1.ACC1|ORG1|LOC1";

    private DatabaseEngine primary;
    private DatabaseEngine secondary;

    @BeforeEach
    public void setUp() {
        primary = ReplicationAccounts.account("ORG1", "ACC1", "LOC1");
        secondary = ReplicationAccounts.account("ORG1", "ACC2", "LOC2");
        primary.execute("CREATE DATABASE sales");
        primary.execute("CREATE DATABASE plain");
    }

    @AfterEach
    public void tearDown() {
        primary.shutdown();
        secondary.shutdown();
    }

    @Test
    public void aDatabaseEnabledForAccountsIsAPrimaryListedWithThem() {
        assertEngineAnswer("", primary, "SHOW REPLICATION DATABASES");
        assertEngineAnswer("Statement executed successfully.", primary,
            "ALTER DATABASE sales ENABLE REPLICATION TO ACCOUNTS org1.acc2 IGNORE EDITION CHECK");
        final Database sales = primary.getCatalog().getDatabase("SALES");
        assertEquals(true, sales.isReplicationPrimary());
        assertEquals(Arrays.asList("ORG1.ACC2"), sales.getReplicationAccounts());
        assertEngineAnswer(PRIMARY_ROW, primary, "SHOW REPLICATION DATABASES");
        // An account named again is kept once, the primary's own account is never kept among the others, and the
        // accounts stand in the order they were named, the primary's own last.
        assertEngineAnswer("Statement executed successfully.", primary,
            "ALTER DATABASE sales ENABLE REPLICATION TO ACCOUNTS ORG1.ACC2, org1.acc3, org1.acc1, loc9");
        assertEquals(Arrays.asList("ORG1.ACC2", "ORG1.ACC3", "LOC9"), sales.getReplicationAccounts());
        assertEngineAnswer("AWS_US_EAST_1|<TS>|ACC1|SALES||true|ORG1.ACC1.SALES"
            + "|ORG1.ACC2, ORG1.ACC3, LOC9, ORG1.ACC1|ORG1.ACC1|ORG1|LOC1", primary, "SHOW REPLICATION DATABASES");
        assertEngineAnswer("Statement executed successfully.", primary,
            "ALTER DATABASE sales ENABLE FAILOVER TO ACCOUNTS org1.acc3");
        assertEquals(Arrays.asList("ORG1.ACC3"), sales.getFailoverAccounts());
        assertEngineAnswer("AWS_US_EAST_1|<TS>|ACC1|SALES||true|ORG1.ACC1.SALES"
            + "|ORG1.ACC2, ORG1.ACC3, LOC9, ORG1.ACC1|ORG1.ACC3, ORG1.ACC1|ORG1|LOC1", primary,
            "SHOW REPLICATION DATABASES LIKE 'sal%'");
        assertEngineAnswer("", primary, "SHOW REPLICATION DATABASES LIKE 'plain'");
        // A primary is a standard database of no origin.
        assertEngineAnswer("<TS>|SALES|N|N||SYSADMIN|||1|STANDARD|ROLE|null|null|null", primary,
            "SHOW DATABASES LIKE 'SALES'");
    }

    @Test
    public void replicationIsDisabledForSomeAccountsOrForAllAndThePrimaryStaysOne() {
        primary.execute("ALTER DATABASE sales ENABLE REPLICATION TO ACCOUNTS org1.acc2, org1.acc3");
        primary.execute("ALTER DATABASE sales ENABLE FAILOVER TO ACCOUNTS org1.acc2, org1.acc3");
        assertEngineAnswer("Statement executed successfully.", primary,
            "ALTER DATABASE sales DISABLE REPLICATION TO ACCOUNTS org1.acc3, org1.nosuch");
        assertEngineAnswer("AWS_US_EAST_1|<TS>|ACC1|SALES||true|ORG1.ACC1.SALES|ORG1.ACC2, ORG1.ACC1"
            + "|ORG1.ACC2, ORG1.ACC3, ORG1.ACC1|ORG1|LOC1", primary, "SHOW REPLICATION DATABASES");
        assertEngineAnswer("Statement executed successfully.", primary, "ALTER DATABASE sales DISABLE FAILOVER");
        assertEngineAnswer("Statement executed successfully.", primary, "ALTER DATABASE sales DISABLE REPLICATION");
        // Replication disabled for every account, the database is still listed, as its own account's primary.
        assertEngineAnswer("AWS_US_EAST_1|<TS>|ACC1|SALES||true|ORG1.ACC1.SALES|ORG1.ACC1|ORG1.ACC1|ORG1|LOC1",
            primary, "SHOW REPLICATION DATABASES");
        // A database replication was never enabled for is none of them, and disabling changes nothing.
        assertEngineAnswer("Statement executed successfully.", primary, "ALTER DATABASE plain DISABLE REPLICATION");
        assertEquals(false, primary.getCatalog().getDatabase("PLAIN").isReplicationPrimary());
    }

    @Test
    public void theStatementsAreReadAsDocumentedAndRefusedWhereTheyStop() {
        final String[][] refused = {
            {"ALTER DATABASE sales ENABLE REPLICATION",
                "REFUSED SQL compilation error: | syntax error line 1 at position 39 unexpected '<EOF>'."},
            {"ALTER DATABASE sales ENABLE REPLICATION TO ACCOUNTS",
                "REFUSED SQL compilation error: | syntax error line 1 at position 51 unexpected '<EOF>'."},
            {"ALTER DATABASE sales ENABLE REPLICATION TO org1.acc2",
                "REFUSED SQL compilation error: | syntax error line 1 at position 43 unexpected 'org1'."},
            {"ALTER DATABASE sales ENABLE REPLICATION TO ACCOUNTS org1.acc2 IGNORE EDITION",
                "REFUSED SQL compilation error: | syntax error line 1 at position 76 unexpected '<EOF>'."},
            {"ALTER DATABASE sales ENABLE FAILOVER TO ACCOUNTS org1.acc2 IGNORE EDITION CHECK",
                "REFUSED SQL compilation error: | syntax error line 1 at position 59 unexpected 'IGNORE'."},
            {"ALTER DATABASE sales DISABLE REPLICATION TO ACCOUNTS org1.acc2 IGNORE EDITION CHECK",
                "REFUSED SQL compilation error: | syntax error line 1 at position 63 unexpected 'IGNORE'."},
            {"ALTER DATABASE sales ENABLE REPLICAS TO ACCOUNTS org1.acc2",
                "REFUSED SQL compilation error: | syntax error line 1 at position 28 unexpected 'REPLICAS'."},
            {"ALTER DATABASE sales DISABLE",
                "REFUSED SQL compilation error: | syntax error line 1 at position 28 unexpected '<EOF>'."},
            {"ALTER DATABASE sales DISABLE REPLICATION TO ACCOUNTS",
                "REFUSED SQL compilation error: | syntax error line 1 at position 52 unexpected '<EOF>'."},
            {"ALTER DATABASE sales REFRESH now",
                "REFUSED SQL compilation error: | syntax error line 1 at position 29 unexpected 'now'."},
            {"ALTER DATABASE sales PRIMARY KEY",
                "REFUSED SQL compilation error: | syntax error line 1 at position 29 unexpected 'KEY'."},
            {"ALTER DATABASE sales ENABLE REPLICATION TO ACCOUNTS a.b.c",
                "REFUSED SQL compilation error: account identifier 'A.B.C' has too many qualifiers"},
            {"ALTER DATABASE sales DISABLE FAILOVER TO ACCOUNTS org1.acc2, a.b.c",
                "REFUSED SQL compilation error: account identifier 'A.B.C' has too many qualifiers"},
            {"ALTER DATABASE nosuch ENABLE REPLICATION TO ACCOUNTS org1.acc2",
                "REFUSED SQL compilation error: | Database 'NOSUCH' does not exist or not authorized."
                    + " Your primary role SYSADMIN must have USAGE or any other privilege granted on DATABASE"
                    + " NOSUCH."},
            {"ALTER DATABASE snowflake ENABLE REPLICATION TO ACCOUNTS org1.acc2",
                "REFUSED Database 'SNOWFLAKE' is read-only"},
            {"ALTER DATABASE sales REFRESH", "REFUSED Database 'SALES' is not a secondary database."},
            {"ALTER DATABASE sales PRIMARY", "REFUSED Database 'SALES' is not a secondary database."},
        };
        for (final String[] cell : refused) {
            assertEngineAnswer(cell[1], primary, cell[0]);
        }
        assertEngineAnswer("Statement executed successfully.", primary,
            "ALTER DATABASE IF EXISTS nosuch ENABLE REPLICATION TO ACCOUNTS org1.acc2");
        assertEngineAnswer("", primary, "SHOW REPLICATION DATABASES");
        // The words stay names: a database called by one of them is altered as any other.
        for (final String word : new String[] {"refresh", "primary", "enable", "disable", "replication", "failover"}) {
            assertEngineAnswer("Database " + word.toUpperCase(Locale.ROOT) + " successfully created.",
                primary, "CREATE DATABASE " + word);
            assertEngineAnswer("Statement executed successfully.", primary,
                "ALTER DATABASE " + word + " SET COMMENT = 'c'");
            assertEngineAnswer("Statement executed successfully.", primary,
                "ALTER DATABASE " + word + " ENABLE REPLICATION TO ACCOUNTS org1.acc2");
            assertEngineAnswer(word.toUpperCase(Locale.ROOT) + " successfully dropped.", primary,
                "DROP DATABASE " + word);
        }
    }

    @Test
    public void aSecondaryDatabaseIsCreatedOfAPrimaryThatAllowsItsAccount() {
        // The primary's account is known: the database must be there, a primary, and enabled for this account.
        assertEngineAnswer("REFUSED Primary database 'ORG1.ACC1.NOSUCH' does not exist or not authorized.", secondary,
            "CREATE DATABASE r1 AS REPLICA OF org1.acc1.nosuch");
        assertEngineAnswer("REFUSED Replication of database 'ORG1.ACC1.SALES' is not enabled to account 'ORG1.ACC2'.",
            secondary, "CREATE DATABASE r1 AS REPLICA OF org1.acc1.sales");
        primary.execute("ALTER DATABASE sales ENABLE REPLICATION TO ACCOUNTS org1.acc3");
        assertEngineAnswer("REFUSED Replication of database 'ORG1.ACC1.SALES' is not enabled to account 'ORG1.ACC2'.",
            secondary, "CREATE DATABASE r1 AS REPLICA OF org1.acc1.sales");
        assertEngineAnswer("", secondary, "SHOW DATABASES LIKE 'R1'");
        primary.execute("ALTER DATABASE sales ENABLE REPLICATION TO ACCOUNTS org1.acc2");
        primary.execute("ALTER DATABASE sales DISABLE REPLICATION TO ACCOUNTS org1.acc3");
        assertEngineAnswer("Database SALES successfully created.", secondary,
            "CREATE DATABASE sales AS REPLICA OF org1.acc1.sales");
        // By the primary account's locator, and under another name.
        assertEngineAnswer("Database SALES_2 successfully created.", secondary,
            "CREATE DATABASE sales_2 AS REPLICA OF loc1.sales DATA_RETENTION_TIME_IN_DAYS = 3 COMMENT = 'two'");
        assertEngineAnswer("REFUSED SQL compilation error: account identifier 'A.B.C' has too many qualifiers",
            secondary, "CREATE DATABASE r1 AS REPLICA OF a.b.c.sales");
        // A secondary database takes no tag of its own.
        secondary.execute("CREATE DATABASE tags");
        secondary.execute("CREATE TAG tags.public.t1");
        assertEngineAnswer("REFUSED Unsupported feature 'TAG'.", secondary,
            "CREATE DATABASE r1 AS REPLICA OF org1.acc1.sales WITH TAG (tags.public.t1 = 'v')");
        secondary.execute("DROP DATABASE tags");
        // A secondary database's origin is its primary, as it was written; its kind is a database's.
        assertEngineAnswer("<TS>|SALES|N|N|ORG1.ACC1.SALES|SYSADMIN|||1|STANDARD|ROLE|null|null|null"
            + " ;; <TS>|SALES_2|N|N|LOC1.SALES|SYSADMIN|two||3|STANDARD|ROLE|null|null|null",
            secondary, "SHOW DATABASES LIKE 'SALES%'");
        // Each account lists the primary before its secondaries, the other account's rows beside its own.
        final String rows = PRIMARY_ROW
            + " ;; AWS_US_EAST_1|<TS>|ACC2|SALES||false|ORG1.ACC1.SALES|||ORG1|LOC2"
            + " ;; AWS_US_EAST_1|<TS>|ACC2|SALES_2|two|false|LOC1.SALES|||ORG1|LOC2";
        assertEngineAnswer(rows, secondary, "SHOW REPLICATION DATABASES");
        assertEngineAnswer(rows, primary, "SHOW REPLICATION DATABASES");
        assertEngineAnswer(PRIMARY_ROW + " ;; AWS_US_EAST_1|<TS>|ACC2|SALES||false|ORG1.ACC1.SALES|||ORG1|LOC2",
            secondary, "SHOW REPLICATION DATABASES WITH PRIMARY org1.acc1.sales");
        assertEngineAnswer(PRIMARY_ROW + " ;; AWS_US_EAST_1|<TS>|ACC2|SALES_2|two|false|LOC1.SALES|||ORG1|LOC2",
            secondary, "SHOW REPLICATION DATABASES WITH PRIMARY loc1.sales");
        assertEngineAnswer("", secondary, "SHOW REPLICATION DATABASES WITH PRIMARY org1.acc1.plain");
        assertEngineAnswer("AWS_US_EAST_1|<TS>|ACC2|SALES_2|two|false|LOC1.SALES|||ORG1|LOC2", secondary,
            "SHOW REPLICATION DATABASES LIKE '%_2'");
        // A secondary database is no primary: replication is enabled for none.
        assertEngineAnswer("REFUSED Database 'SALES' is a secondary database.", secondary,
            "ALTER DATABASE sales ENABLE REPLICATION TO ACCOUNTS org1.acc1");
        assertEngineAnswer("REFUSED Database 'SALES' is a secondary database.", secondary,
            "ALTER DATABASE sales DISABLE FAILOVER");
        // Dropped, a secondary database is listed no more.
        assertEngineAnswer("SALES_2 successfully dropped.", secondary, "DROP DATABASE sales_2");
        assertEngineAnswer("SALES successfully dropped.", secondary, "DROP DATABASE sales");
        assertEngineAnswer("", secondary, "SHOW REPLICATION DATABASES");
        assertEngineAnswer(PRIMARY_ROW, primary, "SHOW REPLICATION DATABASES");
    }

    @Test
    public void aDatabaseIsReplicatedWithinItsOwnAccount() {
        primary.execute("ALTER DATABASE sales ENABLE REPLICATION TO ACCOUNTS org1.acc2");
        assertEngineAnswer("Database SALES_LOCAL successfully created.", primary,
            "CREATE DATABASE sales_local AS REPLICA OF org1.acc1.sales");
        assertEngineAnswer(PRIMARY_ROW + " ;; AWS_US_EAST_1|<TS>|ACC1|SALES_LOCAL||false|ORG1.ACC1.SALES|||ORG1|LOC1",
            primary, "SHOW REPLICATION DATABASES");
        // Replication disabled for every other account, the account itself takes no replica either.
        primary.execute("ALTER DATABASE sales DISABLE REPLICATION");
        assertEngineAnswer("REFUSED Replication of database 'ORG1.ACC1.SALES' is not enabled to account 'ORG1.ACC1'.",
            primary, "CREATE DATABASE sales_local2 AS REPLICA OF org1.acc1.sales");
    }

    @Test
    public void aRefreshFindsItsPrimaryEachTimeItIsAsked() {
        primary.execute("ALTER DATABASE sales ENABLE REPLICATION TO ACCOUNTS org1.acc2");
        secondary.execute("CREATE DATABASE sales AS REPLICA OF org1.acc1.sales");
        assertEngineAnswer("Statement executed successfully.", secondary, "ALTER DATABASE sales REFRESH");
        // The primary is asked each time: replication disabled since, or the primary gone, the refresh is denied.
        primary.execute("ALTER DATABASE sales DISABLE REPLICATION TO ACCOUNTS org1.acc2");
        assertEngineAnswer("REFUSED Replication of database 'ORG1.ACC1.SALES' is not enabled to account 'ORG1.ACC2'.",
            secondary, "ALTER DATABASE sales REFRESH");
        // A primary is not dropped before its secondary database is, so it goes from the name by another way.
        primary.execute("ALTER DATABASE sales RENAME TO sold");
        assertEngineAnswer("REFUSED Primary database 'ORG1.ACC1.SALES' does not exist or not authorized.", secondary,
            "ALTER DATABASE sales REFRESH");
        assertEngineAnswer("Statement executed successfully.", secondary, "ALTER DATABASE IF EXISTS nosuch REFRESH");
        // A promotion is read and is no feature of the engine.
        assertEngineAnswer("REFUSED Unsupported feature 'ALTER DATABASE PRIMARY'.", secondary,
            "ALTER DATABASE sales PRIMARY");
    }

    @Test
    public void anAccountNoPeerIsKnownForIsTakenAtItsWordUnlessConfiguredOtherwise() {
        // No engine is ORG9.ACC9: the accounts are kept, the secondary declared, and only a refresh refused.
        assertEngineAnswer("Statement executed successfully.", primary,
            "ALTER DATABASE sales ENABLE REPLICATION TO ACCOUNTS org9.acc9");
        assertEngineAnswer("Database FAR successfully created.", secondary,
            "CREATE DATABASE far AS REPLICA OF \"org9\".\"acc9\".\"SOMEDB\"");
        assertEngineAnswer("AWS_US_EAST_1|<TS>|ACC2|FAR||false|org9.acc9.SOMEDB|||ORG1|LOC2", secondary,
            "SHOW REPLICATION DATABASES");
        assertEngineAnswer("REFUSED Secondary database 'FAR' cannot be refreshed: the account of its primary"
            + " 'org9.acc9.SOMEDB' is not known to this account.", secondary, "ALTER DATABASE far REFRESH");

        final EngineConfig strict = ReplicationAccounts.config("ORG1", "ACC5", "LOC5");
        strict.setProperty(EngineConfig.PROP_REPLICATION_UNKNOWN_ACCOUNTS, "refuse");
        final DatabaseEngine refusing = new DatabaseEngine(strict);
        try {
            refusing.execute("CREATE DATABASE d");
            assertEngineAnswer("REFUSED SQL compilation error: | Account 'ORG9.ACC9' does not exist or not authorized.",
                refusing, "ALTER DATABASE d ENABLE REPLICATION TO ACCOUNTS org1.acc1, org9.acc9");
            assertEquals(false, refusing.getCatalog().getDatabase("D").isReplicationPrimary());
            assertEngineAnswer("Statement executed successfully.", refusing,
                "ALTER DATABASE d ENABLE REPLICATION TO ACCOUNTS org1.acc1, loc2");
            assertEngineAnswer("Statement executed successfully.", refusing,
                "ALTER DATABASE d DISABLE REPLICATION TO ACCOUNTS org9.acc9");
            assertEngineAnswer("REFUSED SQL compilation error: | Account 'ORG9.ACC9' does not exist or not authorized.",
                refusing, "CREATE DATABASE far AS REPLICA OF org9.acc9.somedb");
        } finally {
            refusing.shutdown();
        }
    }

    @Test
    public void anAccountConfiguredAtAUrlIsKnownAndNothingIsFetchedFromIt() {
        final EngineConfig config = ReplicationAccounts.config("ORG1", "ACC6", "LOC6");
        config.setProperty(EngineConfig.PROP_REPLICATION_UNKNOWN_ACCOUNTS, "refuse");
        config.setProperty(EngineConfig.PROP_REPLICATION_PEER_PREFIX + "ORG7.ACC7", "http://localhost:18581");
        config.setProperty(EngineConfig.PROP_REPLICATION_PEER_PREFIX + "ORG7.ACC7.user", "REPL");
        config.setProperty(EngineConfig.PROP_REPLICATION_PEER_PREFIX + "ORG7.ACC7.password", "pw");
        final DatabaseEngine engine = new DatabaseEngine(config);
        try {
            engine.execute("CREATE DATABASE d");
            assertEngineAnswer("Statement executed successfully.", engine,
                "ALTER DATABASE d ENABLE REPLICATION TO ACCOUNTS org7.acc7");
            final ReplicationPeer peer = ReplicationPeers.find("ORG7", "ACC7", engine);
            assertEquals(ConfiguredReplicationPeer.class, peer.getClass());
            assertEquals("http://localhost:18581|REPL|pw", ((ConfiguredReplicationPeer) peer).url() + "|"
                + ((ConfiguredReplicationPeer) peer).user() + "|" + ((ConfiguredReplicationPeer) peer).password());
            assertEngineAnswer(
                "REFUSED Unsupported feature 'replication from account ORG7.ACC7 at http://localhost:18581'.",
                engine, "CREATE DATABASE far AS REPLICA OF org7.acc7.somedb");
            assertEquals("", answer(engine, "SHOW DATABASES LIKE 'FAR'"));
        } finally {
            engine.shutdown();
        }
    }
}
