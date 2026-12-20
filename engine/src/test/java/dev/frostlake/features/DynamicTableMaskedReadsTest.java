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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The masking policies a dynamic table's column list attaches apply however the table is read: now, AT or BEFORE a
 * point, as CHANGES and through a stream on it.
 */
public class DynamicTableMaskedReadsTest {

    private DatabaseEngine engine;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        engine.execute("CREATE DATABASE d");
        engine.execute("USE d.PUBLIC");
        engine.execute("CREATE WAREHOUSE w");
        engine.execute("CREATE TABLE b (k INT, v VARCHAR)");
        engine.execute("INSERT INTO b VALUES (1, 'one')");
        engine.execute("CREATE MASKING POLICY mp AS (x VARCHAR) RETURNS VARCHAR -> '***'");
        engine.execute("CREATE DYNAMIC TABLE dt (k, v MASKING POLICY mp) TARGET_LAG = '1 day' WAREHOUSE = w"
            + " AS SELECT k, v FROM b");
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private String answer(final String sql) {
        final ResultSet rows = engine.executeQuery(sql);
        final StringBuilder out = new StringBuilder();
        while (rows.next()) {
            out.append(out.length() == 0 ? "" : " ;; ");
            for (int i = 0; i < rows.getColumnCount(); i++) {
                out.append(i == 0 ? "" : "|").append(rows.getValue(i));
            }
        }
        return out.toString();
    }

    @Test
    public void aReadAtAPointIsMasked() {
        assertEquals("1|***", answer("SELECT k, v FROM dt"));
        assertEquals("1|***", answer("SELECT k, v FROM dt AT(OFFSET => 0)"));
        assertEquals("1|***", answer("SELECT * FROM dt AT(OFFSET => 0)"));
        assertEquals("0", answer("SELECT COUNT(*) FROM dt AT(OFFSET => 0) WHERE v = 'one'"));
        assertEquals("1|***", answer("SELECT x.k, x.v FROM dt BEFORE(OFFSET => 0) x"));
    }

    @Test
    public void changesAndAStreamAreMasked() {
        engine.execute("CREATE STREAM s ON DYNAMIC TABLE dt");
        engine.execute("SET since = (SELECT CURRENT_TIMESTAMP()::VARCHAR)");
        engine.execute("INSERT INTO b VALUES (2, 'two')");
        engine.execute("SELECT SYSTEM$WAIT(1)");
        engine.execute("ALTER DYNAMIC TABLE dt REFRESH");
        assertEquals("2|***|INSERT", answer("SELECT k, v, METADATA$ACTION FROM s"));
        assertEquals("2|***|INSERT", answer("SELECT k, v, METADATA$ACTION FROM dt CHANGES(INFORMATION => DEFAULT)"
            + " AT(TIMESTAMP => $since::TIMESTAMP_TZ)"));
    }
}
