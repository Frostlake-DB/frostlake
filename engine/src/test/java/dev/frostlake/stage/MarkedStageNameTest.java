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

package dev.frostlake.stage;

import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.Test;

/**
 * A '#' and an '&amp;' written in the name of a stage are characters of the name, which keeps them.
 */
public class MarkedStageNameTest extends MeasuredCellsTestSupport {

    @Test
    public void theNameKeepsTheMark() {
        assertAnswer("REFUSED SQL compilation error: | Stage 'TEST_DB.TEST_SCHEMA.\"ST#X\"' does not exist or not "
            + "authorized. Your primary role <ROLE> must have at least one privilege granted on STAGE "
            + "TEST_DB.TEST_SCHEMA.\"ST#X\".",
            "LIST @st#x");
        assertAnswer("REFUSED SQL compilation error: | Stage 'TEST_DB.TEST_SCHEMA.\"ST&X\"' does not exist or not "
            + "authorized. Your primary role <ROLE> must have at least one privilege granted on STAGE "
            + "TEST_DB.TEST_SCHEMA.\"ST&X\".",
            "LIST @st&x");
        assertEngineAnswer("REFUSED SQL compilation error: | Stage 'TEST_DB.TEST_SCHEMA.\"ST&X\"' does not exist or not "
            + "authorized. Your primary role <ROLE> must have at least one privilege granted on STAGE "
            + "TEST_DB.TEST_SCHEMA.\"ST&X\".",
            "SELECT $1 FROM @st&x");
        assertEngineAnswer("REFUSED SQL compilation error: | Stage 'TEST_DB.TEST_SCHEMA.\"ST#X\"' does not exist or not "
            + "authorized. Your primary role <ROLE> must have at least one privilege granted on STAGE "
            + "TEST_DB.TEST_SCHEMA.\"ST#X\".",
            "LIST @st#x/a#b");
    }

    @Test
    public void theStageIsReadByIt() {
        engine.execute("CREATE STAGE \"ST#X\"");
        assertEngineAnswer("",
            "LIST @st#x");
        assertEngineAnswer("0",
            "SELECT COUNT(*) FROM @st#x s");
    }
}
