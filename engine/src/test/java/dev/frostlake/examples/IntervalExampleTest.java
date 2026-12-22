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

package dev.frostlake.examples;

import dev.frostlake.DatabaseEngine;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Examples of INTERVAL constants, which are added to and taken from dates and timestamps
 */
public class IntervalExampleTest {

    @Test
    public void demonstrateIntervalExpressions() {
        final DatabaseEngine engine = new DatabaseEngine();
        try {
            engine.execute("CREATE DATABASE demo_db");
            engine.execute("USE DATABASE demo_db");

            // Each unit, in its singular and its plural form
            final String[][] units = {
                {"7 days", "2024-01-22 10:30:00.000"}, {"1 day", "2024-01-16 10:30:00.000"},
                {"24 hours", "2024-01-16 10:30:00.000"}, {"1 hour", "2024-01-15 11:30:00.000"},
                {"30 minutes", "2024-01-15 11:00:00.000"}, {"1 minute", "2024-01-15 10:31:00.000"},
                {"45 seconds", "2024-01-15 10:30:45.000"}, {"1 second", "2024-01-15 10:30:01.000"},
                {"3 months", "2024-04-15 10:30:00.000"}, {"1 month", "2024-02-15 10:30:00.000"},
                {"2 years", "2026-01-15 10:30:00.000"}, {"1 year", "2025-01-15 10:30:00.000"},
                {"1 day, 2 hours", "2024-01-16 12:30:00.000"},
            };
            for (final String[] unit : units) {
                assertEquals(unit[1], ExampleRows.of(engine, "SELECT TO_VARCHAR('2024-01-15 10:30:00'::TIMESTAMP_NTZ"
                    + " + INTERVAL '" + unit[0] + "', 'YYYY-MM-DD HH24:MI:SS.FF3')"), unit[0]);
            }

            // Subtracted from a date
            assertEquals("2023-12-31", ExampleRows.of(engine, "SELECT TO_VARCHAR('2024-01-31'::DATE - INTERVAL '1 month')"));

            // Over a table's column
            engine.execute("CREATE TABLE events (id INTEGER, starts DATE)");
            engine.execute("INSERT INTO events VALUES (1, '2024-02-28'), (2, '2024-12-31')");
            assertEquals("1|2024-02-29 ;; 2|2025-01-01",
                ExampleRows.of(engine, "SELECT id, TO_VARCHAR(starts + INTERVAL '1 day') FROM events ORDER BY id"));
        } finally {
            engine.shutdown();
        }
    }
}
