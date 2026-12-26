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
 * ALTER TABLE ... SET takes NULL for a property: the comment and the retention time go back to what the table has
 * without one, while a switch is refused it, invalid value 'null', and a table that is not there is reported first.
 */
public class AlterTableSetNullTest extends MeasuredCellsTestSupport {

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE t (id INT) COMMENT = 'x' DATA_RETENTION_TIME_IN_DAYS = 1");
        engine.execute("CREATE VIEW v AS SELECT 1 a");
    }

    @Test
    public void nullIsTakenOrJudgedByTheProperty() {
        assertCells(new String[][] {
            {"ALTER TABLE t SET COMMENT = NULL",
                "Statement executed successfully."},
            {"ALTER TABLE t SET DATA_RETENTION_TIME_IN_DAYS = NULL",
                "Statement executed successfully."},
            {"ALTER TABLE t SET CHANGE_TRACKING = NULL",
                "REFUSED SQL compilation error: | invalid value 'null' for property 'CHANGE_TRACKING'"},
            {"SELECT COMMENT FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME = 'T'",
                "null"},
        });
    }

    @Test
    public void aMissingTableIsReportedFirst() {
        assertCells(new String[][] {
            {"ALTER TABLE nosuch SET CHANGE_TRACKING = NULL",
                "REFUSED SQL compilation error: | Table 'TEST_DB.TEST_SCHEMA.NOSUCH' does not exist or not "
                + "authorized. Your primary role <ROLE> must have at least one privilege granted on TABLE "
                + "TEST_DB.TEST_SCHEMA.NOSUCH."},
            {"ALTER TABLE nosuch SET COMMENT = NULL",
                "REFUSED SQL compilation error: | Table 'TEST_DB.TEST_SCHEMA.NOSUCH' does not exist or not "
                + "authorized. Your primary role <ROLE> must have at least one privilege granted on TABLE "
                + "TEST_DB.TEST_SCHEMA.NOSUCH."},
        });
    }

    @Test
    public void theOtherPropertiesFollowTheirKind() {
        assertCells(new String[][] {
            {"ALTER TABLE t SET COMMENT = 'a', CHANGE_TRACKING = NULL",
                "REFUSED SQL compilation error: | invalid value 'null' for property "
                + "'CHANGE_TRACKING'", ENGINE_ONLY},
            {"SELECT COMMENT FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME = 'T'",
                "x", ENGINE_ONLY},
            {"ALTER TABLE t SET COMMENT = 'a', COMMENT = NULL, MAX_DATA_EXTENSION_TIME_IN_DAYS = NULL",
                "Statement executed successfully.", ENGINE_ONLY},
            {"SELECT COMMENT FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME = 'T'",
                "null", ENGINE_ONLY},
            {"ALTER TABLE t SET ENABLE_SCHEMA_EVOLUTION = NULL",
                "REFUSED SQL compilation error: | invalid value 'null' for property "
                + "'ENABLE_SCHEMA_EVOLUTION'", ENGINE_ONLY},
            {"ALTER TABLE t SET STAGE_FILE_FORMAT = NULL",
                "REFUSED SQL compilation error: | invalid value 'null' for property "
                + "'STAGE_FILE_FORMAT'", ENGINE_ONLY},
            {"ALTER TABLE t SET NOSUCH = NULL",
                "REFUSED SQL compilation error: | invalid property 'NOSUCH' for 'TABLE'", ENGINE_ONLY},
            {"ALTER TABLE t SET LOG_LEVEL = NULL",
                "REFUSED SQL compilation error: | cannot set parameter 'LOG_LEVEL' at 'TABLE'", ENGINE_ONLY},
            {"ALTER TABLE v SET COMMENT = NULL",
                "REFUSED SQL compilation error: Object found is of type 'VIEW', not specified "
                + "type 'TABLE'.", ENGINE_ONLY},
            {"ALTER TABLE IF EXISTS nosuch SET COMMENT = NULL",
                "Statement executed successfully.", ENGINE_ONLY},
        });
    }

    @Test
    public void aSchemaAndADatabaseTakeNoNull() {
        assertCells(new String[][] {
            {"ALTER SCHEMA test_schema SET COMMENT = NULL",
                "REFUSED SQL compilation error: | syntax error line 1 at position 29 unexpected "
                + "'COMMENT'. | syntax error line 1 at position 39 unexpected 'NULL'.", ENGINE_ONLY},
            {"ALTER DATABASE test_db SET DATA_RETENTION_TIME_IN_DAYS = NULL",
                "REFUSED SQL compilation error: | syntax error line 1 at position 27 unexpected "
                + "'DATA_RETENTION_TIME_IN_DAYS'.", ENGINE_ONLY},
        });
    }

    @Test
    public void theExtensionTimeAndTheCollationTakeNull() {
        assertCells(new String[][] {
            {"ALTER TABLE t SET MAX_DATA_EXTENSION_TIME_IN_DAYS = NULL",
                "Statement executed successfully."},
            {"ALTER TABLE t SET DEFAULT_DDL_COLLATION = NULL",
                "Statement executed successfully."},
        });
    }
}
