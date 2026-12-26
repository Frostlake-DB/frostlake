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

import dev.frostlake.DatabaseEngine;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ALTER ACCOUNT SET DATA_RETENTION_TIME_IN_DAYS is the retention of every database, schema and table that sets none
 * itself and stands under nothing that does (documented): whatever was created before or after it, what SHOW
 * PARAMETERS tells at level ACCOUNT, how far back time travel reads and whether a DROP can be undone.
 */
public class AccountRetentionTest {

    private DatabaseEngine engine;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        engine.execute("CREATE DATABASE src");
        engine.execute("CREATE SCHEMA src.s");
        engine.execute("CREATE TABLE src.s.a (id INT)");
        engine.execute("INSERT INTO src.s.a VALUES (1)");
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private String cells(final String sql, final String... columns) {
        final ResultSet result = engine.executeQuery(sql);
        assertEquals(1, result.getRowCount(), sql);
        final Row row = result.getRows().get(0);
        final StringBuilder out = new StringBuilder();
        for (final String column : columns) {
            int index = -1;
            for (int i = 0; i < result.getColumns().size(); i++) {
                index = column.equalsIgnoreCase(result.getColumns().get(i).getName()) ? i : index;
            }
            out.append(out.length() == 0 ? "" : ", ").append(row.getValue(index));
        }
        return out.toString();
    }

    private String parameter(final String in) {
        return cells("SHOW PARAMETERS LIKE 'DATA_RETENTION_TIME_IN_DAYS' IN " + in, "value", "default", "level");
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
    public void everyLevelBelowTheAccountShowsItsValue() {
        final String[] objects = {"DATABASE src", "SCHEMA src.s", "TABLE src.s.a"};
        for (final String object : objects) {
            assertEquals("1, 1, ", parameter(object), object);
        }
        engine.execute("ALTER ACCOUNT SET DATA_RETENTION_TIME_IN_DAYS = 0");
        for (final String object : objects) {
            assertEquals("0, 1, ACCOUNT", parameter(object), object);
        }
        engine.execute("ALTER DATABASE src SET DATA_RETENTION_TIME_IN_DAYS = 2");
        assertEquals("2, 1, DATABASE", parameter("DATABASE src"));
        assertEquals("2, 1, DATABASE", parameter("TABLE src.s.a"));
        engine.execute("ALTER DATABASE src UNSET DATA_RETENTION_TIME_IN_DAYS");
        engine.execute("ALTER ACCOUNT UNSET DATA_RETENTION_TIME_IN_DAYS");
        for (final String object : objects) {
            assertEquals("1, 1, ", parameter(object), object);
        }
    }

    @Test
    public void theListingsTellTheAccountsRetention() {
        engine.execute("ALTER ACCOUNT SET DATA_RETENTION_TIME_IN_DAYS = 5");
        engine.execute("CREATE TRANSIENT SCHEMA src.tr");
        assertEquals("5", cells("SHOW DATABASES LIKE 'SRC'", "retention_time"));
        assertEquals("5", cells("SHOW SCHEMAS LIKE 'S' IN DATABASE src", "retention_time"));
        assertEquals("1", cells("SHOW SCHEMAS LIKE 'TR' IN DATABASE src", "retention_time"));
        assertEquals("5", cells("SHOW TABLES LIKE 'A' IN SCHEMA src.s", "retention_time"));
        assertEquals("5", cells("SELECT retention_time FROM src.INFORMATION_SCHEMA.TABLES WHERE table_name = 'A'",
            "retention_time"));
    }

    @Test
    public void whatIsDroppedUnderAnAccountWithNoRetentionStaysDropped() {
        engine.execute("ALTER ACCOUNT SET DATA_RETENTION_TIME_IN_DAYS = 0");
        engine.execute("CREATE DATABASE x1 CLONE src");
        assertEquals("0, 1, ACCOUNT", parameter("DATABASE x1"));
        engine.execute("DROP TABLE x1.s.a");
        assertEquals("Table A did not exist or was purged.", refusal("UNDROP TABLE x1.s.a"));
        engine.execute("DROP SCHEMA x1.s");
        assertEquals("Schema S did not exist or was purged.", refusal("UNDROP SCHEMA x1.s"));
        engine.execute("DROP DATABASE x1");
        assertEquals("Database X1 did not exist or was purged.",
            refusal("UNDROP DATABASE x1"));
        // A database's own retention still keeps it.
        engine.execute("CREATE DATABASE x2 CLONE src DATA_RETENTION_TIME_IN_DAYS = 1");
        engine.execute("DROP DATABASE x2");
        engine.execute("UNDROP DATABASE x2");
        assertEquals("1", cells("SELECT COUNT(*) AS n FROM x2.s.a", "n"));
    }

    @Test
    public void timeTravelReachesAsFarAsTheAccountLetsIt() {
        engine.execute("SET first_write = LAST_QUERY_ID()");
        assertEquals("1", cells("SELECT COUNT(*) AS n FROM src.s.a AT(STATEMENT => $first_write)", "n"));
        engine.execute("ALTER ACCOUNT SET DATA_RETENTION_TIME_IN_DAYS = 0");
        assertTrue(refusal("SELECT COUNT(*) FROM src.s.a AT(STATEMENT => $first_write)")
            .contains("Time travel data is not available for table A."));
    }
}
