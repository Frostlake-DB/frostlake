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

import dev.frostlake.config.EngineConfig;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A stream of the secondary's account over a view of a secondary database's table reads on over every refresh: the
 * table is the same table after it, tracked as before it, and the rows the refresh changed are the stream's changes.
 */
public class ReplicaTrackedTablesTest {

    private static final String CHANGES =
        "SELECT a, b, METADATA$ACTION, METADATA$ISUPDATE FROM loc.public.s ORDER BY a, METADATA$ACTION";

    @TempDir
    private Path dir;
    private ReplicaTestAccount primary;
    private ReplicaTestAccount secondary;

    @AfterEach
    public void stop() {
        if (primary != null) {
            primary.close();
        }
        if (secondary != null) {
            secondary.close();
        }
    }

    private void start(final boolean parallelWrites, final Properties settings) {
        primary = ReplicaTestAccount.open("PRIM", parallelWrites);
        primary.run("CREATE DATABASE src", "USE SCHEMA src.public",
            "CREATE TABLE t (a INT, b VARCHAR)", "INSERT INTO t VALUES (1, 'x'), (2, 'y')",
            "CREATE TABLE u (a INT, c VARCHAR)", "INSERT INTO u VALUES (1, 'c1'), (2, 'c2')",
            "CREATE TABLE k (a INT) CHANGE_TRACKING = TRUE", "INSERT INTO k VALUES (1)");
        secondary = ReplicaTestAccount.open("SEC", parallelWrites, settings);
        secondary.replicate("rep", primary, "src");
        refresh();
        secondary.run("CREATE DATABASE loc", "CREATE VIEW loc.public.v AS SELECT a, b FROM rep.public.t",
            "CREATE STREAM loc.public.s ON VIEW loc.public.v");
    }

    private void refresh() {
        secondary.refresh("REP", primary, "SRC");
    }

    private void changeRows() {
        primary.run("INSERT INTO t VALUES (3, 'z')", "UPDATE t SET b = 'yy' WHERE a = 2", "DELETE FROM t WHERE a = 1");
    }

    private Properties logged() {
        final Properties settings = new Properties();
        settings.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        settings.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        return settings;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefreshThatChangesNoRowLeavesTheStreamEmpty(final boolean parallelWrites) {
        start(parallelWrites, new Properties());
        primary.run("CREATE TABLE another (x INT)");
        refresh();
        refresh();
        secondary.assertEngineAnswer("", CHANGES);
        secondary.assertEngineAnswer("false", "SELECT SYSTEM$STREAM_HAS_DATA('loc.public.s')");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theRowsARefreshChangedAreTheStreamsChanges(final boolean parallelWrites) {
        start(parallelWrites, new Properties());
        changeRows();
        refresh();
        final String changes = "1|x|DELETE|false ;; 2|y|DELETE|true ;; 2|yy|INSERT|true ;; 3|z|INSERT|false";
        secondary.assertEngineAnswer("true", "SELECT SYSTEM$STREAM_HAS_DATA('loc.public.s')");
        secondary.assertEngineAnswer(changes, CHANGES);
        // They add up over refreshes, and a write that consumes the stream moves it on.
        primary.run("DELETE FROM t WHERE a = 3", "INSERT INTO t VALUES (4, 'w')");
        refresh();
        secondary.assertEngineAnswer("1|x|DELETE|false ;; 2|y|DELETE|true ;; 2|yy|INSERT|true ;; 4|w|INSERT|false",
            CHANGES);
        secondary.run("CREATE TABLE loc.public.took AS SELECT a, b FROM loc.public.s");
        secondary.assertEngineAnswer("", CHANGES);
        primary.run("INSERT INTO t VALUES (5, 'v')");
        refresh();
        secondary.assertEngineAnswer("5|v|INSERT|false", CHANGES);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aTableThePrimaryTracksFeedsTheStreamToo(final boolean parallelWrites) {
        start(parallelWrites, new Properties());
        secondary.run("CREATE VIEW loc.public.vk AS SELECT a FROM rep.public.k",
            "CREATE STREAM loc.public.sk ON VIEW loc.public.vk");
        primary.run("INSERT INTO k VALUES (5)");
        refresh();
        secondary.assertEngineAnswer("5|INSERT", "SELECT a, METADATA$ACTION FROM loc.public.sk");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aStreamOverAJoinReadsTheRowsOfBothMoments(final boolean parallelWrites) {
        start(parallelWrites, new Properties());
        secondary.run("CREATE VIEW loc.public.j AS SELECT t.a, b, c FROM rep.public.t t JOIN rep.public.u u"
            + " ON t.a = u.a", "CREATE STREAM loc.public.sj ON VIEW loc.public.j");
        primary.run("UPDATE u SET c = 'c22' WHERE a = 2", "INSERT INTO t VALUES (3, 'z')",
            "INSERT INTO u VALUES (3, 'c3')");
        refresh();
        secondary.assertEngineAnswer("2|y|c2|DELETE ;; 2|y|c22|INSERT ;; 3|z|c3|INSERT",
            "SELECT a, b, c, METADATA$ACTION FROM loc.public.sj ORDER BY a, METADATA$ACTION");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aCloneOfTheStreamsDatabaseReadsOnToo(final boolean parallelWrites) {
        start(parallelWrites, new Properties());
        secondary.run("CREATE DATABASE copied CLONE loc");
        changeRows();
        refresh();
        secondary.assertEngineAnswer("1|DELETE ;; 2|DELETE ;; 2|INSERT ;; 3|INSERT",
            "SELECT a, METADATA$ACTION FROM copied.public.s ORDER BY a, METADATA$ACTION");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aColumnAddedOrDroppedOnThePrimaryIsNoChangeOfARow(final boolean parallelWrites) {
        start(parallelWrites, new Properties());
        changeRows();
        refresh();
        final String changes = "1|x|DELETE|false ;; 2|y|DELETE|true ;; 2|yy|INSERT|true ;; 3|z|INSERT|false";
        primary.run("ALTER TABLE t ADD COLUMN c INT DEFAULT 7");
        refresh();
        secondary.assertEngineAnswer(changes, CHANGES);
        primary.run("ALTER TABLE t DROP COLUMN c", "ALTER TABLE t ADD COLUMN d INT");
        refresh();
        secondary.assertEngineAnswer(changes, CHANGES);
        secondary.assertEngineAnswer("2|yy|null ;; 3|z|null", "SELECT * FROM rep.public.t ORDER BY a");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aTrackedTableKeepsItsVersionsOverRefreshes(final boolean parallelWrites) {
        start(parallelWrites, new Properties());
        secondary.run("SET before = (SELECT CURRENT_TIMESTAMP()::VARCHAR)");
        changeRows();
        refresh();
        secondary.assertEngineAnswer("1|x ;; 2|y",
            "SELECT a, b FROM rep.public.t AT (TIMESTAMP => $before::TIMESTAMP_LTZ) ORDER BY a");
        secondary.assertEngineAnswer("2|yy ;; 3|z", "SELECT a, b FROM rep.public.t ORDER BY a");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theStreamReadsOnAfterARestart(final boolean parallelWrites) {
        start(parallelWrites, logged());
        changeRows();
        refresh();
        final String changes = "1|x|DELETE|false ;; 2|y|DELETE|true ;; 2|yy|INSERT|true ;; 3|z|INSERT|false";
        assertEquals(changes, secondary.say(CHANGES));
        for (int restart = 0; restart < 2; restart++) {
            secondary.close();
            secondary = ReplicaTestAccount.open("SEC", parallelWrites, logged());
            secondary.assertEngineAnswer(changes, CHANGES);
        }
        primary.run("INSERT INTO t VALUES (4, 'w')");
        refresh();
        secondary.assertEngineAnswer(changes + " ;; 4|w|INSERT|false", CHANGES);
    }
}
