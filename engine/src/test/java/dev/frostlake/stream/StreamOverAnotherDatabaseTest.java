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

package dev.frostlake.stream;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A stream captures the refreshes of a dynamic table and of a stage that live in another database. */
public class StreamOverAnotherDatabaseTest extends BaseDatabaseTest {

    @AfterEach
    public void dropTheOther() {
        engine.execute("DROP DATABASE IF EXISTS stream_home_db");
    }

    private List<String> rows(final String sql) {
        final List<String> rows = new ArrayList<>();
        for (final Row row : engine.executeQuery(sql).getRows()) {
            rows.add(String.valueOf(row.getValues()));
        }
        return rows;
    }

    @Test
    public void aDynamicTablesRefreshIsCaptured() {
        engine.execute("CREATE TABLE src (a INT) CHANGE_TRACKING = TRUE");
        engine.execute("INSERT INTO src VALUES (1)");
        engine.execute("CREATE DYNAMIC TABLE dt TARGET_LAG = '1 day' WAREHOUSE = COMPUTE_WH REFRESH_MODE = INCREMENTAL "
            + "AS SELECT a FROM src");
        engine.execute("CREATE DATABASE stream_home_db");
        engine.execute("CREATE STREAM stream_home_db.public.s ON DYNAMIC TABLE test_db.test_schema.dt");
        engine.execute("INSERT INTO test_db.test_schema.src VALUES (2)");
        engine.execute("ALTER DYNAMIC TABLE test_db.test_schema.dt REFRESH");
        assertEquals(Arrays.asList("[2, INSERT]"), rows("SELECT a, METADATA$ACTION FROM stream_home_db.public.s"));
        engine.execute("ALTER DYNAMIC TABLE test_db.test_schema.dt RENAME TO test_db.test_schema.dt2");
        engine.execute("INSERT INTO test_db.test_schema.src VALUES (3)");
        engine.execute("ALTER DYNAMIC TABLE test_db.test_schema.dt2 REFRESH");
        assertEquals(Arrays.asList("[2, INSERT]", "[3, INSERT]"),
            rows("SELECT a, METADATA$ACTION FROM stream_home_db.public.s ORDER BY a"));
    }

    @Test
    public void aStagesRefreshIsCaptured() {
        engine.execute("CREATE STAGE st DIRECTORY = (ENABLE = TRUE)");
        engine.execute("CREATE DATABASE stream_home_db");
        engine.execute("CREATE STREAM stream_home_db.public.s ON STAGE test_db.test_schema.st");
        assertEquals(Collections.<String>emptyList(), rows("SELECT relative_path FROM stream_home_db.public.s"));
        engine.execute("COPY INTO @test_db.test_schema.st/one.csv FROM (SELECT 1) SINGLE = TRUE");
        engine.execute("ALTER STAGE test_db.test_schema.st REFRESH");
        assertEquals(Arrays.asList("[one.csv, INSERT]"),
            rows("SELECT relative_path, METADATA$ACTION FROM stream_home_db.public.s"));
    }
}
