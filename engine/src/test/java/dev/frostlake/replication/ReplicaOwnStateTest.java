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

import dev.frostlake.metastore.model.Table;
import dev.frostlake.persistence.DatabaseCopy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What belongs to the secondary database stays over its refreshes - the privileges granted in its account, the
 * identities its tables took there - and a copy is refused, not waited for without end, where its account's engine
 * stays held.
 */
public class ReplicaOwnStateTest {

    private static volatile CountDownLatch paused;
    private static volatile CountDownLatch resumed;

    private ReplicaTestAccount primary;
    private ReplicaTestAccount secondary;

    /**
     * What the work that holds the primary's engine runs: it tells the test it is there, and waits to be let on.
     *
     * @param value any number
     * @return the number
     */
    public static int pause(final int value) {
        paused.countDown();
        try {
            if (!resumed.await(2, TimeUnit.MINUTES)) {
                throw new IllegalStateException("the paused statement was never let on");
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        return value;
    }

    private void start(final boolean parallelWrites, final Properties primarySettings) {
        primary = ReplicaTestAccount.open("PRIM", parallelWrites, primarySettings);
        secondary = ReplicaTestAccount.open("SEC", parallelWrites);
        primary.run("CREATE DATABASE src", "USE SCHEMA src.public",
            "CREATE TABLE t (id INT)", "INSERT INTO t VALUES (1)", "CREATE TABLE u (id INT)");
        secondary.run("CREATE ROLE reader");
        secondary.replicate("rep", primary, "src");
        secondary.refresh("REP", primary, "SRC");
    }

    @AfterEach
    public void stop() {
        if (primary != null) {
            primary.close();
        }
        if (secondary != null) {
            secondary.close();
        }
    }

    private static Table table(final ReplicaTestAccount account, final String database, final String name) {
        return account.engine().getCatalog().databaseExact(database).schemaExact("PUBLIC").getTable(name);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aPrivilegeGrantedInTheSecondaryAccountStaysWhileItsObjectDoes(final boolean parallelWrites) {
        start(parallelWrites, new Properties());
        secondary.run("GRANT USAGE ON DATABASE rep TO ROLE reader", "GRANT USAGE ON SCHEMA rep.public TO ROLE reader",
            "GRANT SELECT ON TABLE rep.public.t TO ROLE reader", "GRANT SELECT ON TABLE rep.public.u TO ROLE reader");
        primary.run("INSERT INTO t VALUES (2)", "DROP TABLE u");
        secondary.refresh("REP", primary, "SRC");
        secondary.assertEngineAnswer("SELECT|TABLE|REP.PUBLIC.T ;; USAGE|DATABASE|REP ;; USAGE|SCHEMA|REP.PUBLIC",
            "SHOW GRANTS TO ROLE reader ->> SELECT \"privilege\", \"granted_on\", \"name\" FROM $1 ORDER BY 1, 2");
        // A table of the dropped one's name that the primary makes later is another table: nothing is granted on it.
        primary.run("CREATE TABLE u (id INT)");
        secondary.refresh("REP", primary, "SRC");
        secondary.assertEngineAnswer("SELECT|TABLE|REP.PUBLIC.T ;; USAGE|DATABASE|REP ;; USAGE|SCHEMA|REP.PUBLIC",
            "SHOW GRANTS TO ROLE reader ->> SELECT \"privilege\", \"granted_on\", \"name\" FROM $1 ORDER BY 1, 2");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aTableKeepsTheIdentityItTookInTheSecondaryAccountFromRefreshToRefresh(final boolean parallelWrites) {
        start(parallelWrites, new Properties());
        final long first = table(secondary, "REP", "T").getTableId();
        assertNotEquals(table(primary, "SRC", "T").getTableId(), first);
        primary.run("INSERT INTO t VALUES (2)", "ALTER TABLE t RENAME TO renamed");
        secondary.refresh("REP", primary, "SRC");
        assertEquals(first, table(secondary, "REP", "RENAMED").getTableId());
        // A table dropped and made again under its name is another table, there and here.
        primary.run("DROP TABLE renamed", "CREATE TABLE renamed (id INT)");
        secondary.refresh("REP", primary, "SRC");
        assertNotEquals(first, table(secondary, "REP", "RENAMED").getTableId());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aDatabaseReplicatedIntoItsOwnAccountIsRefreshedFromItsPrimaryThere(final boolean parallelWrites) {
        start(parallelWrites, new Properties());
        primary.replicate("local_rep", primary, "src");
        primary.refresh("LOCAL_REP", primary, "SRC");
        assertEquals("1", primary.say("SELECT id FROM local_rep.public.t"));
        primary.run("INSERT INTO src.public.t VALUES (2)");
        assertEquals("1", primary.say("SELECT id FROM local_rep.public.t"));
        primary.refresh("LOCAL_REP", primary, "SRC");
        assertEquals("1 ;; 2", primary.say("SELECT id FROM local_rep.public.t ORDER BY 1"));
        assertNotEquals(table(primary, "SRC", "T").getTableId(), table(primary, "LOCAL_REP", "T").getTableId());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aCopyIsRefusedWhereItsAccountStaysHeldPastTheConfiguredWait(final boolean parallelWrites)
            throws InterruptedException {
        final Properties settings = new Properties();
        settings.setProperty("replication.copyWaitMillis", "200");
        start(parallelWrites, settings);
        paused = new CountDownLatch(1);
        resumed = new CountDownLatch(1);
        // Work that holds the primary's engine alone, as a statement that changes its catalog does.
        final Thread holding = new Thread(new Runnable() {
            @Override
            public void run() {
                primary.engine().access().runAlone(new Runnable() {
                    @Override
                    public void run() {
                        pause(1);
                    }
                });
            }
        }, "primary-holder");
        holding.start();
        assertTrue(paused.await(2, TimeUnit.MINUTES), "the holder never came to its pause");
        final RuntimeException refusal = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                primary.engine().copyOfDatabase("SRC");
            }
        });
        assertEquals("Database 'SRC' could not be read for a refresh: its account was not free within 200"
            + " milliseconds.", refusal.getMessage());
        assertEquals("1", secondary.say("SELECT id FROM rep.public.t"));
        resumed.countDown();
        holding.join(TimeUnit.MINUTES.toMillis(2));
        assertFalse(holding.isAlive(), "the holder did not end");
        final DatabaseCopy copy = primary.engine().copyOfDatabase("SRC");
        assertEquals(1L, copy.rowCount());
    }
}
