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

import dev.frostlake.jdbc.CodedAnswersTestSupport;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;

/**
 * What a CREATE DYNAMIC TABLE is refused for, its code included, and a dynamic table read before its first refresh.
 */
public class DynamicTableCreationRefusalsTest extends CodedAnswersTestSupport {

    @Test
    public void refreshModeAndWarehouse() throws SQLException {
        statement.execute("CREATE OR REPLACE WAREHOUSE wh_dtr");
        statement.execute("CREATE OR REPLACE TABLE src_dtr (a INT, c VARCHAR)");
        statement.execute("ALTER TABLE src_dtr SET CHANGE_TRACKING = TRUE");
        assertEngineAnswer("2758|42601|SQL compilation error: | Invalid refresh mode 'INCREMENTAL': Change query contains "
            + "unsupported operation.",
            "CREATE DYNAMIC TABLE d1 TARGET_LAG = '1 hour' WAREHOUSE = wh_dtr REFRESH_MODE = INCREMENTAL AS SELECT "
            + "s.a, f.value v FROM src_dtr s, LATERAL SPLIT_TO_TABLE(s.c, ',') f");
        assertAnswer("91926|0A000|SQL compilation error: line 0 at position -1: | Change tracking is not supported on queries "
            + "with joins of type '[LATERAL]'.",
            "CREATE DYNAMIC TABLE d3 TARGET_LAG = '1 hour' WAREHOUSE = wh_dtr REFRESH_MODE = INCREMENTAL AS SELECT "
            + "s.a, l.b FROM src_dtr s, LATERAL (SELECT a b FROM src_dtr z WHERE z.a = s.a LIMIT 1) l");
        assertAnswer("90080|22000|Warehouse 'NOWH' does not exist.",
            "CREATE DYNAMIC TABLE d4 TARGET_LAG = '1 hour' WAREHOUSE = nowh AS SELECT a FROM src_dtr");
        statement.execute("CREATE OR REPLACE DYNAMIC TABLE d2 TARGET_LAG = '1 hour' WAREHOUSE = wh_dtr INITIALIZE = ON_SCHEDULE AS "
            + "SELECT a FROM src_dtr");
        assertAnswer("2741|55000|Dynamic Table 'TEST_DB.PUBLIC.D2' is not initialized. Please run a manual refresh or wait "
            + "for a scheduled refresh before querying.",
            "SELECT * FROM d2");
    }

    @Test
    public void stagedFormats() throws SQLException {
        statement.execute("CREATE OR REPLACE TABLE tg_dtr (a INT)");
        assertAnswer("1008|22023|SQL compilation error: | invalid value [1] for parameter 'FIELD_DELIMITER'",
            "ALTER TABLE tg_dtr SET STAGE_FILE_FORMAT = (FIELD_DELIMITER = 1)");
        assertAnswer("1008|22023|SQL compilation error: | invalid value [1] for parameter 'FIELD_DELIMITER'",
            "CREATE TABLE tt1 (a INT) STAGE_FILE_FORMAT = (FIELD_DELIMITER = 1)");
        assertAnswer("1008|22023|SQL compilation error: | invalid value [1] for parameter 'FIELD_DELIMITER'",
            "CREATE DYNAMIC TABLE d5 TARGET_LAG = '1 hour' WAREHOUSE = wh_dtr STAGE_FILE_FORMAT = (FIELD_DELIMITER = "
            + "1) AS SELECT a FROM src_dtr");
        assertAnswer("1008|22023|SQL compilation error: | invalid value [1] for parameter 'FIELD_DELIMITER'",
            "ALTER TABLE nosuch SET STAGE_FILE_FORMAT = (FIELD_DELIMITER = 1)");
        assertAnswer("2003|02000|SQL compilation error: | File format 'NOFMT' does not exist or not authorized. Your primary "
            + "role <ROLE> must have at least one privilege granted on FILE FORMAT NOFMT.",
            "ALTER TABLE nosuch SET STAGE_FILE_FORMAT = 'nofmt'");
        assertEngineAnswer("done",
            "ALTER TABLE tg_dtr SET STAGE_FILE_FORMAT = (FIELD_DELIMITER = '1')");
    }
}
