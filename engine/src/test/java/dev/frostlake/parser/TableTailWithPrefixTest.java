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
 * A table reads WITH before any of its options written name = value, before or after its column list and before the
 * query it is created from, and refuses what follows the option's name where its '=' belongs (live-verified).
 */
public class TableTailWithPrefixTest extends MeasuredCellsTestSupport {

    @Test
    public void propertiesTakeWith() {
        engine.execute("CREATE OR REPLACE TABLE t1 (a INT) WITH COMMENT = 'c' WITH CHANGE_TRACKING = TRUE");
        assertAnswer("c", "SELECT COMMENT FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME = 'T1'");
        engine.execute("CREATE OR REPLACE TABLE t2 WITH COMMENT = 'd' (a INT)");
        assertAnswer("d", "SELECT COMMENT FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME = 'T2'");
        engine.execute("CREATE OR REPLACE TABLE t3 WITH DATA_RETENTION_TIME_IN_DAYS = 0 AS SELECT 1 a");
        assertAnswer("0", "SELECT RETENTION_TIME FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME = 'T3'");
        engine.execute("CREATE OR REPLACE TABLE t4 (a INT) COMMENT = 'c' WITH DATA_RETENTION_TIME_IN_DAYS = 1");
        engine.execute("CREATE OR REPLACE TABLE t5 (a INT) WITH STAGE_COPY_OPTIONS = (ON_ERROR = CONTINUE) "
            + "WITH STAGE_FILE_FORMAT = (TYPE = CSV)");
        assertCells(new String[][] {
            {"CREATE OR REPLACE TABLE t1 (a INT) WITH foo = 1",
                "REFUSED SQL compilation error: | invalid property 'foo' for 'TABLE'"},
        });
    }

    @Test
    public void whatFollowsTheNameIsRefused() {
        assertCells(new String[][] {
            {"CREATE OR REPLACE TABLE t1 (a INT) WITH",
                "REFUSED SQL compilation error: | syntax error line 1 at position 39 unexpected '<EOF>'."},
            {"CREATE OR REPLACE TABLE t1 (a INT) WITH x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 41 unexpected '<EOF>'."},
            {"CREATE OR REPLACE TABLE t1 (a INT) WITH SHOW",
                "REFUSED SQL compilation error: | syntax error line 1 at position 44 unexpected '<EOF>'."},
            {"CREATE OR REPLACE TABLE t1 (a INT) WITH DATA_RETENTION_TIME_IN_DAYS",
                "REFUSED SQL compilation error: | syntax error line 1 at position 67 unexpected '<EOF>'."},
            {"CREATE OR REPLACE TABLE t1 (a INT) WITH CHANGE_TRACKING = TRUE WITH",
                "REFUSED SQL compilation error: | syntax error line 1 at position 67 unexpected '<EOF>'."},
            {"CREATE OR REPLACE TABLE t1 (a INT) WITH COMMENT 'c'",
                "REFUSED SQL compilation error: | syntax error line 1 at position 48 unexpected ''c''."},
            {"CREATE OR REPLACE TABLE t1 (a INT) WITH x (a)",
                "REFUSED SQL compilation error: | syntax error line 1 at position 42 unexpected '('."},
            {"CREATE OR REPLACE TABLE t1 (a INT) WITH x AS (SELECT 1) SELECT 1",
                "REFUSED SQL compilation error: | syntax error line 1 at position 42 unexpected 'AS'."},
            {"CREATE OR REPLACE TABLE t1 (a INT) WITH WITH COMMENT = 'x'",
                "REFUSED SQL compilation error: | syntax error line 1 at position 40 unexpected 'WITH'."},
            {"CREATE OR REPLACE TABLE t1 (a INT) WITH SELECT 1",
                "REFUSED SQL compilation error: | syntax error line 1 at position 40 unexpected 'SELECT'."},
            {"CREATE OR REPLACE TABLE t1 (a INT) WITH ON COMMIT DELETE ROWS",
                "REFUSED SQL compilation error: | syntax error line 1 at position 40 unexpected 'ON'."},
        });
    }

    @Test
    public void aClauseKeywordAfterWithIsAName() {
        assertCells(new String[][] {
            {"CREATE OR REPLACE TABLE t1 (a INT) WITH CLUSTER BY (a)",
                "REFUSED SQL compilation error: | syntax error line 1 at position 48 unexpected 'BY'. | "
                + "syntax error line 1 at position 53 unexpected ')'."},
            {"CREATE OR REPLACE TABLE t1 (a INT) WITH CLUSTER BY (a, b)",
                "REFUSED SQL compilation error: | syntax error line 1 at position 48 unexpected 'BY'. | "
                + "syntax error line 1 at position 53 unexpected ','. | "
                + "syntax error line 1 at position 56 unexpected ')'."},
            {"CREATE OR REPLACE TABLE t1 (a INT) WITH CLUSTER BY x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 48 unexpected 'BY'. | "
                + "syntax error line 1 at position 52 unexpected '<EOF>'."},
            {"CREATE OR REPLACE TABLE t1 (a INT) WITH CLUSTER BY",
                "REFUSED SQL compilation error: | syntax error line 1 at position 48 unexpected 'BY'."},
            {"CREATE OR REPLACE TABLE t1 (a INT) WITH COPY GRANTS",
                "REFUSED SQL compilation error: | syntax error line 1 at position 45 unexpected 'GRANTS'."},
            {"CREATE OR REPLACE TABLE t1 (a INT) WITH COPY GRANTS x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 45 unexpected 'GRANTS'. | "
                + "syntax error line 1 at position 53 unexpected '<EOF>'."},
            {"CREATE OR REPLACE TABLE t1 (a INT) WITH COPY x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 45 unexpected 'x'."},
        });
    }

    @Test
    public void aReservedWordWhereTheEqualsBelongsPassesOverToAList() {
        assertCells(new String[][] {
            {"CREATE OR REPLACE TABLE t1 (a INT) x BY (a)",
                "REFUSED SQL compilation error: | syntax error line 1 at position 37 unexpected 'BY'. | "
                + "syntax error line 1 at position 42 unexpected ')'."},
            {"CREATE OR REPLACE TABLE t1 (a INT) WITH x BY (a)",
                "REFUSED SQL compilation error: | syntax error line 1 at position 42 unexpected 'BY'. | "
                + "syntax error line 1 at position 47 unexpected ')'."},
        });
    }
}
