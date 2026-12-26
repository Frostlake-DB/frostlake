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
package dev.frostlake.ddl;

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A rename onto a name an object of the kind has is refused in one sentence for a role, a user and a warehouse, the
 * one a table, a schema and a database are refused in, and renames nothing. The role's and the warehouse's sentence
 * are taken from those neighbours, so the class runs on the embedded engine.
 */
public class RenameOntoTakenAccountObjectTest extends MeasuredCellsTestSupport {

    @BeforeEach
    public void embeddedOnly() {
        Assumptions.assumeFalse(isLiveSnowflake(), "the sentence is the neighbouring kinds'");
    }

    @Override
    protected void teardownTest() {
        if (!isLiveSnowflake()) {
            actAsAccountAdministrator();
            for (final String name : new String[] {"rot_a", "rot_b"}) {
                engine.execute("DROP ROLE IF EXISTS " + name);
                engine.execute("DROP USER IF EXISTS " + name);
                engine.execute("DROP WAREHOUSE IF EXISTS " + name);
            }
        }
    }

    private static String taken(final String name) {
        return "REFUSED SQL compilation error: | Object '" + name + "' already exists.";
    }

    @Test
    public void everyKindAnswersInOneSentence() {
        actAsAccountAdministrator();
        for (final String kind : new String[] {"ROLE", "USER", "WAREHOUSE"}) {
            engine.execute("CREATE " + kind + " rot_a");
            engine.execute("CREATE " + kind + " rot_b");
            assertAnswer(taken("ROT_B"), "ALTER " + kind + " rot_a RENAME TO rot_b");
            assertAnswer(taken("ROT_B"), "ALTER " + kind + " rot_a RENAME TO \"ROT_B\"");
            // Both are still there under their names.
            engine.execute("SHOW " + kind + "S LIKE 'ROT_%'");
            assertAnswer("ROT_A ;; ROT_B",
                "SELECT \"name\" FROM TABLE(RESULT_SCAN(LAST_QUERY_ID())) ORDER BY \"name\"");
        }
        engine.execute("CREATE TABLE rot_a (a INT)");
        engine.execute("CREATE TABLE rot_b (a INT)");
        assertAnswer(taken("ROT_B"), "ALTER TABLE rot_a RENAME TO rot_b");
    }
}
