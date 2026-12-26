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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CREATE EXTERNAL TABLE with FILE_FORMAT = (FORMAT_NAME = ...) naming no format is refused as the account refuses
 * it: 2003, the name as written upper-cased unless quoted, a partly qualified one by its full name and a missing
 * database by the database. The format is asked for before the list's TYPE is judged and before the stage is
 * looked for, and after a property no external table takes (live-verified).
 */
public class ExternalTableFormatNameTest extends MeasuredCellsTestSupport {


    @BeforeEach
    public void stage() {
        engine.execute("CREATE OR REPLACE STAGE st URL='s3://snowflake-workshop-lab/'");
        engine.execute("CREATE OR REPLACE FILE FORMAT myff TYPE=CSV");
    }

    private static String create(final String name, final String location, final String format) {
        return "CREATE EXTERNAL TABLE " + name + " (a VARCHAR AS (value:c1::varchar)) LOCATION=" + location
            + " AUTO_REFRESH=false REFRESH_ON_CREATE=false FILE_FORMAT=(" + format + ")";
    }

    private static String missing(final String spelled) {
        return "REFUSED SQL compilation error: | File format '" + spelled + "' does not exist or not authorized.";
    }

    /** The answers, a refusal without the privilege hint, which names the session's secondary roles or not. */
    private void assertRefusals(final String[][] cells) {
        for (final String[] cell : cells) {
            final String answer = answer(cell[0]);
            final int hint = answer.indexOf(" Your primary role");
            assertEquals(cell[1], hint < 0 ? answer : answer.substring(0, hint), cell[0]);
        }
    }

    @Test
    public void aMissingFormatIsRefused() {
        assertRefusals(new String[][] {
            {create("e1", "@st/", "FORMAT_NAME='ff'"), missing("FF")},
            {create("e1", "@st/", "FORMAT_NAME=ff"), missing("FF")},
            {create("e1", "@st/", "FORMAT_NAME='public.ff'"),
                missing("TEST_DB.PUBLIC.FF")},
            {create("e1", "@st/", "FORMAT_NAME='\"ff\"'"), missing("\"ff\"")},
            {create("e1", "@st/", "FORMAT_NAME=''"), missing("\"\"")},
            {create("e1", "@st/", "FORMAT_NAME='nodb.public.ff'"),
                "REFUSED SQL compilation error: | Database 'NODB' does not exist or not authorized."},
        });
    }

    @Test
    public void theFormatIsAskedForBeforeTheTypeAndTheStage() {
        assertRefusals(new String[][] {
            {create("e1", "@nost/", "FORMAT_NAME='ff'"), missing("FF")},
            {create("e1", "@st", "FORMAT_NAME='nope' TYPE=XML"), missing("NOPE")},
            {"CREATE EXTERNAL TABLE e1 LOCATION=@nost REFRESH_ON_CREATE=false FILE_FORMAT=(FORMAT_NAME='nope') FOO=1",
                "REFUSED SQL compilation error: | invalid property 'FOO' for 'TABLE'"},
            {"CREATE EXTERNAL TABLE e1 REFRESH_ON_CREATE=false FILE_FORMAT=(FORMAT_NAME='nope')",
                "REFUSED SQL compilation error: | Missing option(s): location"},
        });
    }

    @Test
    public void aFormatThatExistsIsTaken() {
        assertRefusals(new String[][] {
            {create("e2", "@st/", "FORMAT_NAME='myff'"), "Table E2 successfully created."},
            {create("e3", "@st/", "FORMAT_NAME=public.myff"), missing("TEST_DB.PUBLIC.MYFF")},
            {create("e3", "@st/", "FORMAT_NAME=test_schema.myff"), "Table E3 successfully created."},
        });
    }
}
