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

package dev.frostlake.metastore;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Tag;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A schema makes the container of a kind of object with the first object of that kind, so one that holds nothing
 * answers every listing as empty and every lookup as missing, and holds its first object of any kind as a schema
 * that had the container from the start would.
 */
public class EmptySchemaContainersTest extends BaseDatabaseTest {

    private static final String[] KINDS = {
        "TABLES", "VIEWS", "MATERIALIZED VIEWS", "DYNAMIC TABLES", "STREAMS", "TASKS", "ALERTS", "PIPES",
        "SEQUENCES", "STAGES", "FILE FORMATS", "TAGS", "MASKING POLICIES", "ROW ACCESS POLICIES",
        "USER FUNCTIONS", "SECRETS", "NETWORK RULES",
    };

    private static final String TAG_OF_SCHEMA =
        "SELECT SYSTEM$GET_TAG('test_db.bare.cost', 'test_db.bare', 'SCHEMA')";

    private Object firstCell(final String sql) {
        return engine.execute(sql).getResultSets().get(0).getRows().get(0).getValues().get(0);
    }

    private int listed(final String sql) {
        return engine.execute(sql).getResultSets().get(0).getRows().size();
    }

    private String refusal(final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        }).getMessage();
    }

    @Test
    public void aSchemaHoldingNothingListsNothingOfAnyKind() {
        engine.execute("CREATE SCHEMA test_db.bare");
        for (final String kind : KINDS) {
            assertEquals(0, listed("SHOW " + kind + " IN SCHEMA test_db.bare"), kind);
        }
    }

    @Test
    public void aMissingObjectIsRefusedByNameInASchemaHoldingNothing() {
        engine.execute("CREATE SCHEMA test_db.bare");
        assertTrue(refusal("DROP STREAM test_db.bare.nosuch").contains("does not exist or not authorized"));
        assertTrue(refusal("DROP SEQUENCE test_db.bare.nosuch").contains("does not exist or not authorized"));
        assertTrue(refusal("DROP FUNCTION test_db.bare.nosuch(INT)").contains("does not exist or not authorized"));
        assertTrue(refusal("SELECT * FROM test_db.bare.nosuch").contains("does not exist or not authorized"));
        engine.execute("DROP TAG IF EXISTS test_db.bare.nosuch");
        engine.execute("DROP STAGE IF EXISTS test_db.bare.nosuch");
        engine.execute("DROP FILE FORMAT IF EXISTS test_db.bare.nosuch");
    }

    @Test
    public void theFirstObjectOfAKindIsHeldAndASecondOfItsNameRefused() {
        engine.execute("CREATE SCHEMA test_db.bare");
        engine.execute("CREATE SEQUENCE test_db.bare.q");
        engine.execute("CREATE FUNCTION test_db.bare.f(x INT) RETURNS INT AS 'x + 1'");
        engine.execute("CREATE TAG test_db.bare.tg");
        assertEquals(1, listed("SHOW SEQUENCES IN SCHEMA test_db.bare"));
        assertEquals(1, listed("SHOW USER FUNCTIONS IN SCHEMA test_db.bare"));
        assertEquals(1, listed("SHOW TAGS IN SCHEMA test_db.bare"));
        assertTrue(refusal("CREATE SEQUENCE test_db.bare.Q").contains("already exists"));
        engine.execute("DROP SEQUENCE test_db.bare.q");
        assertEquals(0, listed("SHOW SEQUENCES IN SCHEMA test_db.bare"));
        engine.execute("CREATE SEQUENCE test_db.bare.q");
        assertEquals(1, listed("SHOW SEQUENCES IN SCHEMA test_db.bare"));
    }

    @Test
    public void aTemporaryTableHidesAPermanentOneAndItsDropShowsItAgain() {
        engine.execute("CREATE SCHEMA test_db.bare");
        engine.execute("CREATE TABLE test_db.bare.t AS SELECT 1 AS id");
        engine.execute("CREATE TEMPORARY TABLE test_db.bare.t AS SELECT 2 AS id");
        assertEquals("2", String.valueOf(firstCell("SELECT id FROM test_db.bare.t")));
        engine.execute("DROP TABLE test_db.bare.t");
        assertEquals("1", String.valueOf(firstCell("SELECT id FROM test_db.bare.t")));
    }

    @Test
    public void aSchemaSetsAndUnsetsItsFirstTagAndParameter() {
        engine.execute("CREATE SCHEMA test_db.bare");
        engine.execute("CREATE TAG test_db.bare.cost");
        engine.execute("ALTER SCHEMA test_db.bare SET TAG test_db.bare.cost = 'a'");
        assertEquals("a", String.valueOf(firstCell(TAG_OF_SCHEMA)));
        engine.execute("ALTER SCHEMA test_db.bare UNSET TAG test_db.bare.cost");
        assertNull(firstCell(TAG_OF_SCHEMA));
        engine.execute("ALTER SCHEMA test_db.bare SET DEFAULT_DDL_COLLATION = 'en-ci'");
        engine.execute("ALTER SCHEMA test_db.bare UNSET DEFAULT_DDL_COLLATION");
    }

    @Test
    public void aStoreNothingWasEverPutInAnswersReadsAndRemovals() {
        final Schema schema = new Schema("S");
        assertFalse(schema.hasTag("TG"));
        assertTrue(schema.getParameters().entries().isEmpty());
        assertFalse(schema.getParameters().isSet("TIMEZONE"));
        assertNull(schema.getTagValue("X"));
        schema.unsetTag("X");
        assertTrue(schema.getTagValues().isEmpty());
        schema.addTag(new Tag("TG"));
        assertTrue(schema.hasTag("tg"));
        schema.setTag("X", "1");
        assertEquals("1", schema.getTagValue("x"));
    }
}
