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
 * A query over a table's stage reads the table's columns, which no JSON record is: under a JSON format it is refused
 * with the sentence a load into several columns has, even for a table of one VARIANT column, and so is INFER_SCHEMA. A
 * named stage's files are read, and a COPY from the table's stage loads them.
 */
public class JsonTableStageQueryTest extends MeasuredCellsTestSupport {

    private static final String ONE_COLUMN = "REFUSED SQL compilation error: | JSON file format can produce one and "
        + "only one column of type variant, object, or array. Load data into separate columns using the "
        + "MATCH_BY_COLUMN_NAME copy option or copy with transformation.";

    @Override
    protected void setupTest() {
        engine.execute("CREATE FILE FORMAT jf TYPE = JSON");
        engine.execute("CREATE FILE FORMAT cf TYPE = CSV");
        engine.execute("CREATE TABLE tv (v VARIANT)");
        stageLocalFile("%tv", "d.json", "{\"a\":1}\n{\"a\":2}\n");
        engine.execute("CREATE STAGE ns");
        stageLocalFile("ns", "d.json", "{\"a\":1}\n{\"a\":2}\n");
    }

    @Test
    public void aTableStageIsNotReadAsJson() {
        assertCells(new String[][] {
            {"SELECT $1 FROM @%tv (FILE_FORMAT => 'jf')", ONE_COLUMN},
            {"SELECT METADATA$FILENAME FROM @%tv (FILE_FORMAT => 'jf')", ONE_COLUMN},
            {"SELECT * FROM TABLE(INFER_SCHEMA(LOCATION => '@%tv', FILE_FORMAT => 'jf'))", ONE_COLUMN},
            {"SELECT COUNT(*) FROM @%tv (FILE_FORMAT => 'jf') WHERE FALSE", ONE_COLUMN, ENGINE_ONLY},
            {"CREATE VIEW vs AS SELECT $1 x FROM @%tv (FILE_FORMAT => 'jf')", ONE_COLUMN, ENGINE_ONLY},
        });
    }

    @Test
    public void theStagesOwnJsonFormatIsRefusedToo() {
        engine.execute("CREATE TABLE tj (a INT) STAGE_FILE_FORMAT = (TYPE = JSON)");
        assertEngineAnswer(ONE_COLUMN, "SELECT $1 FROM @%tj");
    }

    @Test
    public void aNamedStageAndACopyReadTheFile() {
        assertCells(new String[][] {
            {"SELECT $1:a FROM @ns (FILE_FORMAT => 'jf') ORDER BY 1", "1 ;; 2"},
            {"SELECT $1 FROM @%tv (FILE_FORMAT => 'cf') ORDER BY 1", "{\"a\":1} ;; {\"a\":2}", ENGINE_ONLY},
        });
        engine.execute("COPY INTO tv FROM (SELECT $1 FROM @%tv) FILE_FORMAT = (FORMAT_NAME = 'jf')");
        engine.execute("COPY INTO tv FROM @%tv FILE_FORMAT = (FORMAT_NAME = 'jf') FORCE = TRUE");
        assertAnswer("4|6", "SELECT COUNT(*), SUM(v:a::INT) FROM tv");
    }
}
