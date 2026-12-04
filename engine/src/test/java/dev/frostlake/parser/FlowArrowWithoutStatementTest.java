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

package dev.frostlake.parser;

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.Test;

/**
 * A block's flow arrow chains statements only: what follows it must open one. A semicolon, another arrow or END
 * after it is refused where it stands, and a statement after it runs as the next of the block (live-verified).
 */
public class FlowArrowWithoutStatementTest extends MeasuredCellsTestSupport {

    @Test
    public void aSemicolonAfterTheArrowIsRefused() {
        assertCells(new String[][] {
            {"BEGIN SHOW TABLES IN nosuch x ->> ; END;",
                "REFUSED SQL compilation error: | syntax error line 1 at position 34 unexpected ';'."},
            {"BEGIN SELECT 1 ->> ; END;",
                "REFUSED SQL compilation error: | syntax error line 1 at position 19 unexpected ';'."},
            {"BEGIN SELECT 1 ->> ; RETURN 1; END;",
                "REFUSED SQL compilation error: | syntax error line 1 at position 19 unexpected ';'."},
            {"BEGIN SELECT 1 ->>; RETURN 1; END;",
                "REFUSED SQL compilation error: | syntax error line 1 at position 18 unexpected ';'."},
            {"BEGIN SELECT 1 ->> \n ; RETURN 1; END;",
                "REFUSED SQL compilation error: | syntax error line 2 at position 1 unexpected ';'."},
            {"BEGIN SELECT 1 ->> /* c */ ; RETURN 1; END;",
                "REFUSED SQL compilation error: | syntax error line 1 at position 27 unexpected ';'."},
            {"SELECT 1 ->> ;",
                "REFUSED SQL compilation error: | syntax error line 1 at position 13 unexpected ';'."},
        });
    }

    @Test
    public void anEndOrAnotherArrowAfterTheArrowIsRefused() {
        assertCells(new String[][] {
            {"BEGIN SELECT 1 ->> END;",
                "REFUSED SQL compilation error: | syntax error line 1 at position 19 unexpected 'END'."},
            {"BEGIN SELECT 1 ->> ->> SELECT 2; RETURN 1; END;",
                "REFUSED SQL compilation error: | syntax error line 1 at position 19 unexpected '->>'."},
        });
    }

    @Test
    public void aStatementAfterTheArrowRuns() {
        assertAnswer("1", "BEGIN SELECT 1 ->> SELECT 2; RETURN 1; END;");
    }
}
