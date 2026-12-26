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

package dev.frostlake.features;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.metastore.DroppedObject;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A database dropped with a retention of 0 is still listed by SHOW DATABASES HISTORY, by its own properties, and
 * holds nothing else: its schemas, tables and routines are let go, and so are the dropped versions of the objects
 * that were dropped inside it before it went. An engine that makes and drops a database per test run would
 * otherwise keep every one of them whole.
 */
public class PurgedDatabaseKeepsNoObjectsTest extends BaseDatabaseTest {

    private static final String EMBEDDED = "reads the engine's own catalog";

    private void makeAndDrop(final String name) {
        engine.execute("CREATE DATABASE " + name + " DATA_RETENTION_TIME_IN_DAYS = 0 COMMENT = 'scratch'");
        engine.execute("CREATE SCHEMA " + name + ".s");
        engine.execute("CREATE TABLE " + name + ".s.t (a INT, b VARCHAR)");
        engine.execute("CREATE TABLE " + name + ".s.gone (a INT)");
        engine.execute("CREATE VIEW " + name + ".s.v AS SELECT a FROM " + name + ".s.t");
        engine.execute("INSERT INTO " + name + ".s.t VALUES (1, 'x')");
        engine.execute("DROP TABLE " + name + ".s.gone");
        engine.execute("DROP DATABASE " + name);
    }

    @Test
    public void thePurgedDatabaseIsListedByItsOwnProperties() {
        makeAndDrop("pd_listed");
        final ResultSet history = engine.executeQuery("SHOW DATABASES HISTORY LIKE 'PD_LISTED'");
        assertEquals(1, history.getRowCount());
        final Row row = history.getRows().get(0);
        assertEquals("PD_LISTED", cell(history, row, "name"));
        assertEquals("scratch", cell(history, row, "comment"));
        assertEquals("0", cell(history, row, "retention_time"));
        assertNotNull(cell(history, row, "dropped_on"));
    }

    @Test
    public void thePurgedDatabaseHoldsNoSchemas() {
        Assumptions.assumeFalse(isLiveSnowflake(), EMBEDDED);
        makeAndDrop("pd_empty");
        final Map<String, List<DroppedObject>> listed = engine.getCatalog().listedOnlyVersions();
        final List<DroppedObject> versions = listed.get("DATABASE:PD_EMPTY");
        assertNotNull(versions, String.valueOf(listed.keySet()));
        assertEquals(1, versions.size());
        final Database kept = (Database) versions.get(0).getObject();
        assertEquals("PD_EMPTY", kept.getName());
        assertTrue(kept.getAllSchemas().isEmpty(), "a purged database keeps none of its schemas");
    }

    @Test
    public void whatWasDroppedInsideIsForgottenWithIt() {
        Assumptions.assumeFalse(isLiveSnowflake(), EMBEDDED);
        makeAndDrop("pd_inside");
        final Map<String, List<DroppedObject>> listed = engine.getCatalog().listedOnlyVersions();
        for (final String key : listed.keySet()) {
            assertFalse(key.contains(":PD_INSIDE."), "still listed under the purged database: " + key);
        }
        for (final String key : engine.getCatalog().droppedVersions().keySet()) {
            assertFalse(key.contains(":PD_INSIDE."), "still kept under the purged database: " + key);
        }
    }

    @Test
    public void aDatabaseMadeAgainKeepsTheHistoryOfItsName() {
        makeAndDrop("pd_again");
        engine.execute("CREATE DATABASE pd_again");
        final ResultSet history = engine.executeQuery("SHOW DATABASES HISTORY LIKE 'PD_AGAIN'");
        assertEquals(2, history.getRowCount());
        engine.execute("DROP DATABASE pd_again");
    }

    /** The listing ends too: a database per test run, for weeks, would otherwise leave a row each for good. */
    @Test
    public void theListingEndsADayAfterTheDrop() {
        Assumptions.assumeFalse(isLiveSnowflake(), EMBEDDED);
        final Instant now = Instant.now();
        engine.getCatalog().recordDropped("DATABASE:PD_OLD", DroppedObject.restored(new Database("PD_OLD"), null,
            new HashMap<>(), new HashMap<>(), 0, now.minus(Duration.ofHours(25))));
        engine.getCatalog().recordDropped("DATABASE:PD_OLD", DroppedObject.restored(new Database("PD_OLD"), null,
            new HashMap<>(), new HashMap<>(), 0, now.minus(Duration.ofHours(23))));
        engine.getCatalog().recordDropped("DATABASE:PD_OLDER", DroppedObject.restored(new Database("PD_OLDER"), null,
            new HashMap<>(), new HashMap<>(), 0, now.minus(Duration.ofDays(3))));
        assertEquals(1, engine.executeQuery("SHOW DATABASES HISTORY LIKE 'PD_OLD%'").getRowCount());
        final Map<String, List<DroppedObject>> listed = engine.getCatalog().listedOnlyVersions();
        assertEquals(1, listed.get("DATABASE:PD_OLD").size());
        assertFalse(listed.containsKey("DATABASE:PD_OLDER"), "a name with nothing left to list is let go");
    }
}
