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

import dev.frostlake.persistence.ReplicaRefreshOutcome;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A secondary database takes its primary's content at a refresh: the first refresh fills it, a later one replaces
 * what it held, and what the primary dropped in between is gone.
 */
public class ReplicaRefreshTest {

    private ReplicaTestAccount primary;
    private ReplicaTestAccount secondary;

    private void start(final boolean parallelWrites) {
        primary = ReplicaTestAccount.open("PRIM", parallelWrites);
        secondary = ReplicaTestAccount.open("SEC", parallelWrites);
        primary.run("CREATE DATABASE src", "USE SCHEMA src.public",
            "CREATE TABLE t (id INT PRIMARY KEY, name VARCHAR)",
            "INSERT INTO t VALUES (1, 'one'), (2, 'two')",
            "CREATE VIEW v AS SELECT id, name FROM t WHERE id > 1",
            "CREATE SCHEMA other", "CREATE TABLE other.u (v VARIANT)",
            "INSERT INTO other.u SELECT PARSE_JSON('{\"k\": [1, 2]}')", "USE SCHEMA src.public");
        secondary.replicate("rep", primary, "src");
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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theFirstRefreshFillsTheSecondaryDatabase(final boolean parallelWrites) {
        start(parallelWrites);
        final ReplicaRefreshOutcome outcome = secondary.refresh("REP", primary, "SRC");
        assertEquals(2, outcome.tables());
        assertEquals(3L, outcome.rowsShared());
        assertEquals(0L, outcome.rowsCopied());
        assertTrue(outcome.wasBuiltBeside());
        assertEquals("1|one ;; 2|two", secondary.say("SELECT id, name FROM rep.public.t ORDER BY id"));
        assertEquals("[1,2]", secondary.say("SELECT v:k FROM rep.other.u").replaceAll("\\s", ""));
        assertEquals("2|two", secondary.say("SELECT * FROM rep.public.v"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aLaterRefreshReplacesTheContentAndDropsWhatThePrimaryDropped(final boolean parallelWrites) {
        start(parallelWrites);
        secondary.refresh("REP", primary, "SRC");
        primary.run("UPDATE t SET name = 'uno' WHERE id = 1", "DELETE FROM t WHERE id = 2",
            "INSERT INTO t VALUES (3, 'three')", "DROP SCHEMA other", "DROP VIEW v",
            "CREATE TABLE w (x INT)", "INSERT INTO w VALUES (7)");
        // Until the refresh the secondary holds what the first one gave it.
        assertEquals("1|one ;; 2|two", secondary.say("SELECT id, name FROM rep.public.t ORDER BY id"));
        secondary.refresh("REP", primary, "SRC");
        assertEquals("1|uno ;; 3|three", secondary.say("SELECT id, name FROM rep.public.t ORDER BY id"));
        assertEquals("7", secondary.say("SELECT x FROM rep.public.w"));
        assertEquals("INFORMATION_SCHEMA ;; PUBLIC",
            secondary.say("SELECT schema_name FROM rep.information_schema.schemata ORDER BY 1"));
        assertEquals("T ;; W", secondary.say(
            "SELECT table_name FROM rep.information_schema.tables WHERE table_schema = 'PUBLIC' ORDER BY 1"));
        // The primary is as its own statements left it.
        assertEquals("1|uno ;; 3|three", primary.say("SELECT id, name FROM src.public.t ORDER BY id"));
    }
}
