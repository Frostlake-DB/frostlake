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
import dev.frostlake.storage.ResultSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A dynamic table's retention, its own or the one it takes from its schema, is the same in every listing. */
public class DynamicTableRetentionListingTest extends BaseDatabaseTest {

    @BeforeEach
    public void dynamicTable() {
        engine.execute("CREATE WAREHOUSE w");
        engine.execute("CREATE TABLE src (a INT)");
        engine.execute("""
            CREATE DYNAMIC TABLE dt TARGET_LAG = '1 day' WAREHOUSE = w DATA_RETENTION_TIME_IN_DAYS = 5
            AS SELECT a FROM src""");
    }

    private String cell(final String sql, final String column) {
        final ResultSet result = engine.executeQuery(sql);
        assertEquals(1, result.getRows().size(), sql);
        return String.valueOf(result.getRows().get(0).getValue(result.getColumnIndex(column)));
    }

    private void assertListedRetention(final String days) {
        assertEquals(days, cell("SHOW TABLES LIKE 'DT'", "retention_time"));
        assertEquals(days, cell("SHOW OBJECTS LIKE 'DT'", "retention_time"));
        assertEquals(days, cell(
            "SELECT retention_time FROM information_schema.tables WHERE table_name = 'DT'", "RETENTION_TIME"));
        assertEquals(days, cell("SHOW PARAMETERS LIKE 'DATA_RETENTION_TIME_IN_DAYS' IN TABLE dt", "value"));
    }

    @Test
    public void itsOwnRetentionIsListed() {
        assertListedRetention("5");
        engine.execute("ALTER DYNAMIC TABLE dt SET DATA_RETENTION_TIME_IN_DAYS = 2");
        assertListedRetention("2");
    }

    @Test
    public void withoutOneTheSchemasIsListed() {
        engine.execute("ALTER DYNAMIC TABLE dt UNSET DATA_RETENTION_TIME_IN_DAYS");
        assertListedRetention("1");
        engine.execute("ALTER SCHEMA test_schema SET DATA_RETENTION_TIME_IN_DAYS = 3");
        assertListedRetention("3");
    }
}
