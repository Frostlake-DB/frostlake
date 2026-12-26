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
 * A word after the complete tag list of an ALTER … SET TAG of a warehouse or of a kind this engine does not model
 * (live-verified). An application package, an application, a dataset and a class's instance refuse the word where it
 * stands. A model, a git repository and a warehouse read TAG as a property's name: they refuse the tag's name, then
 * read the properties after the list.
 */
public class SetTagTrailingWordTest extends MeasuredCellsTestSupport {

    @Test
    public void theWordIsRefusedWhereItStands() {
        assertCells(new String[][] {
            {"ALTER APPLICATION PACKAGE x SET TAG t = 'v' COMMENT = 'c'",
                "REFUSED SQL compilation error: | syntax error line 1 at position 44 unexpected 'COMMENT'."},
            {"ALTER APPLICATION PACKAGE x SET TAG t = 'v', u = 'w' COMMENT = 'c'",
                "REFUSED SQL compilation error: | syntax error line 1 at position 53 unexpected 'COMMENT'."},
            {"ALTER APPLICATION PACKAGE x SET TAG t = 'v' DATA_RETENTION_TIME_IN_DAYS = 1",
                "REFUSED SQL compilation error: | syntax error line 1 at position 44 unexpected "
                + "'DATA_RETENTION_TIME_IN_DAYS'."},
            {"ALTER APPLICATION PACKAGE x SET TAG t = 'v' foo = 1",
                "REFUSED SQL compilation error: | syntax error line 1 at position 44 unexpected 'foo'."},
            {"ALTER APPLICATION PACKAGE x SET TAG t = 'v' COMMENT",
                "REFUSED SQL compilation error: | syntax error line 1 at position 44 unexpected 'COMMENT'."},
            {"ALTER APPLICATION PACKAGE x SET TAG t = 'v' x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 44 unexpected 'x'."},
            {"ALTER APPLICATION PACKAGE a SET TAG t = 'v' x y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 44 unexpected 'x'."},
            {"ALTER APPLICATION PACKAGE a SET TAG t = 'v' TAG u = 'w'",
                "REFUSED SQL compilation error: | syntax error line 1 at position 44 unexpected 'TAG'."},
            {"ALTER APPLICATION PACKAGE IF EXISTS a SET TAG t = 'v' COMMENT = 'c'",
                "REFUSED SQL compilation error: | syntax error line 1 at position 54 unexpected 'COMMENT'."},
            {"ALTER APPLICATION a SET TAG t = 'v' COMMENT = 'c'",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'COMMENT'."},
            {"ALTER DATASET d SET TAG t = 'v' x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 32 unexpected 'x'."},
            {"ALTER SNOWFLAKE.ML.ANOMALY_DETECTION d SET TAG t = 'v' COMMENT = 'c'",
                "REFUSED SQL compilation error: | syntax error line 1 at position 55 unexpected 'COMMENT'."},
        });
    }

    @Test
    public void aModelRefusesTheTagsName() {
        assertCells(new String[][] {
            {"ALTER MODEL m SET TAG t = 'v' COMMENT = 'c'",
                "REFUSED SQL compilation error: | syntax error line 1 at position 22 unexpected 't'."},
            {"ALTER MODEL m SET TAG t = 'v', u = 'w' COMMENT = 'c'",
                "REFUSED SQL compilation error: | syntax error line 1 at position 22 unexpected 't'."},
            {"ALTER MODEL m SET TAG t = 'v' DEFAULT_VERSION = 'x'",
                "REFUSED SQL compilation error: | syntax error line 1 at position 22 unexpected 't'."},
            {"ALTER MODEL IF EXISTS m SET TAG t = 'v' COMMENT = 'c'",
                "REFUSED SQL compilation error: | syntax error line 1 at position 32 unexpected 't'."},
            {"ALTER MODEL m SET TAG t = 'v' x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 22 unexpected 't'. | "
                + "syntax error line 1 at position 31 unexpected '<EOF>'."},
            {"ALTER MODEL m SET TAG t = 'v' COMMENT",
                "REFUSED SQL compilation error: | syntax error line 1 at position 22 unexpected 't'. | "
                + "syntax error line 1 at position 30 unexpected 'COMMENT'."},
            {"ALTER MODEL m SET TAG t = 'v' TAG u = 'w'",
                "REFUSED SQL compilation error: | syntax error line 1 at position 22 unexpected 't'. | "
                + "syntax error line 1 at position 30 unexpected 'TAG'."},
            {"ALTER MODEL m SET TAG t = 'v' x y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 22 unexpected 't'. | "
                + "syntax error line 1 at position 32 unexpected 'y'."},
            {"ALTER MODEL m SET TAG t = 'v' SELECT 1",
                "REFUSED SQL compilation error: | syntax error line 1 at position 22 unexpected 't'. | "
                + "syntax error line 1 at position 30 unexpected 'SELECT'."},
            {"ALTER MODEL m SET TAG t = 'v' (",
                "REFUSED SQL compilation error: | syntax error line 1 at position 22 unexpected 't'. | "
                + "syntax error line 1 at position 30 unexpected '('."},
            {"ALTER MODEL m SET TAG t = 'v' 'x'",
                "REFUSED SQL compilation error: | syntax error line 1 at position 22 unexpected 't'. | "
                + "syntax error line 1 at position 30 unexpected ''x''."},
            {"ALTER MODEL m SET TAG db.s.t = 'v' COMMENT = 'c'",
                "REFUSED SQL compilation error: | syntax error line 1 at position 22 unexpected 'db'. | "
                + "syntax error line 1 at position 29 unexpected '='."},
            {"ALTER MODEL m SET TAG t = 'v' COMMENT = 'c' x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 22 unexpected 't'. | "
                + "syntax error line 1 at position 45 unexpected '<EOF>'."},
            {"ALTER GIT REPOSITORY d SET TAG t = 'v' COMMENT = 'c'",
                "REFUSED SQL compilation error: | syntax error line 1 at position 31 unexpected 't'."},
        });
    }

    @Test
    public void aWarehouseReadsEveryWordAsAName() {
        assertCells(new String[][] {
            {"ALTER WAREHOUSE w SET TAG t = 'v' COMMENT = 'c'",
                "REFUSED SQL compilation error: | syntax error line 1 at position 26 unexpected 't'."},
            {"ALTER WAREHOUSE w SET TAG t = 'v' WAREHOUSE_SIZE = XSMALL",
                "REFUSED SQL compilation error: | syntax error line 1 at position 26 unexpected 't'."},
            {"ALTER WAREHOUSE w SET TAG t = 'v' x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 26 unexpected 't'. | "
                + "syntax error line 1 at position 35 unexpected '<EOF>'."},
            {"ALTER WAREHOUSE w SET TAG t = 'v' COMMENT",
                "REFUSED SQL compilation error: | syntax error line 1 at position 26 unexpected 't'. | "
                + "syntax error line 1 at position 41 unexpected '<EOF>'."},
            {"ALTER WAREHOUSE w SET TAG t = 'v' x y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 26 unexpected 't'. | "
                + "syntax error line 1 at position 36 unexpected 'y'. | "
                + "syntax error line 1 at position 37 unexpected '<EOF>'."},
        });
    }
}
