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
import org.junit.jupiter.api.Test;

/**
 * SHOW TERSE INTEGRATIONS, of every kind, is read as SHOW INTEGRATIONS is and answers the listing's own columns - the
 * six, and DIRECTION beside them for the notification integrations; TERSE takes the LIKE and the IN ACCOUNT scope the
 * listing takes, and nothing else (live-verified).
 */
public class ShowTerseIntegrationsTest extends MeasuredCellsTestSupport {

    @Test
    public void terseListsTheColumnsOfTheListing() {
        assertShapes(shape("SHOW INTEGRATIONS"), "SHOW TERSE INTEGRATIONS", "SHOW TERSE INTEGRATIONS LIKE 'zz%'");
        final String[] kinds = {"API", "STORAGE", "NOTIFICATION", "SECURITY", "CATALOG", "EXTERNAL ACCESS"};
        for (final String kind : kinds) {
            assertShape(shape("SHOW " + kind + " INTEGRATIONS"), "SHOW TERSE " + kind + " INTEGRATIONS LIKE 'zz%'");
        }
    }

    @Test
    public void terseTakesNoOtherModifier() {
        assertCells(new String[][] {
            {"SHOW TERSE INTEGRATIONS IN ACCOUNT",
                "REFUSED SQL compilation error: | syntax error line 1 at position 34 unexpected '<EOF>'."},
            {"SHOW TERSE INTEGRATIONS LIKE 'zz%' IN ACCOUNT",
                "REFUSED SQL compilation error: | syntax error line 1 at position 45 unexpected '<EOF>'."},
            {"SHOW TERSE EXTERNAL ACCESS INTEGRATIONS IN ACCOUNT",
                "REFUSED SQL compilation error: | syntax error line 1 at position 50 unexpected '<EOF>'."},
            {"SHOW TERSE INTEGRATIONS LIMIT 1",
                "REFUSED SQL compilation error: | syntax error line 1 at position 24 unexpected 'LIMIT'."},
            {"SHOW TERSE INTEGRATIONS IN DATABASE",
                "REFUSED SQL compilation error: | syntax error line 1 at position 27 unexpected 'DATABASE'."},
            {"SHOW TERSE INTEGRATIONS HISTORY",
                "REFUSED SQL compilation error: | syntax error line 1 at position 24 unexpected 'HISTORY'."},
        });
    }
}
