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
package dev.frostlake.dml;

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.Test;

/**
 * A COPY transformation may take the time of its load with CURRENT_TIMESTAMP, written with or without its
 * parentheses and under a cast: every row of the load carries the one instant of its statement. A pipe whose COPY
 * is written so loads its files, beside a sequence's next value, the paths of the record and the file's metadata
 * columns. A function outside the transformation's list is refused as before.
 */
public class CopyTransformationLoadTimeTest extends MeasuredCellsTestSupport {

    @Override
    protected void setupTest() {
        engine.execute("CREATE STAGE st");
        engine.execute("CREATE FILE FORMAT jf TYPE = JSON");
        stageLocalFile("st", "rows.csv", "1,a\n2,b\n3,c\n");
        stageLocalFile("st", "docs.json", "{\"id\":\"x\",\"n\":1}\n{\"id\":\"y\",\"n\":2}\n");
    }

    @Test
    public void everyRowOfALoadCarriesTheInstantOfItsStatement() {
        engine.execute("CREATE TABLE t (id INT, name VARCHAR, loaded_at TIMESTAMP_LTZ)");
        engine.execute("SET before_load = CURRENT_TIMESTAMP()");
        engine.execute("""
            COPY INTO t FROM (SELECT $1, $2, CURRENT_TIMESTAMP() FROM @st/rows.csv) FILE_FORMAT = (TYPE = 'CSV')""");
        assertEngineAnswer("3|3|1|3", """
            SELECT COUNT(*), COUNT(loaded_at), COUNT(DISTINCT loaded_at),
                   COUNT_IF(loaded_at >= $before_load AND loaded_at <= CURRENT_TIMESTAMP())
            FROM t""");
    }

    @Test
    public void theFunctionIsWrittenWithoutParenthesesAndUnderACast() {
        engine.execute("CREATE TABLE bare (id INT, loaded_at TIMESTAMP_LTZ)");
        engine.execute("CREATE TABLE cast_ntz (id INT, loaded_at TIMESTAMP_NTZ)");
        engine.execute("""
            COPY INTO bare FROM (SELECT $1, CURRENT_TIMESTAMP FROM @st/rows.csv) FILE_FORMAT = (TYPE = 'CSV')""");
        engine.execute("""
            COPY INTO cast_ntz FROM (SELECT $1, CURRENT_TIMESTAMP()::TIMESTAMP_NTZ FROM @st/rows.csv)
            FILE_FORMAT = (TYPE = 'CSV')""");
        assertEngineAnswer("3|3|1", "SELECT COUNT(*), COUNT(loaded_at), COUNT(DISTINCT loaded_at) FROM bare");
        assertEngineAnswer("3|3|1", "SELECT COUNT(*), COUNT(loaded_at), COUNT(DISTINCT loaded_at) FROM cast_ntz");
    }

    @Test
    public void aPipeWhoseCopyTakesTheLoadTimeLoadsItsFiles() {
        engine.execute("CREATE SEQUENCE row_ids");
        engine.execute("""
            CREATE TABLE raw (row_id NUMBER, id VARCHAR, src VARIANT, row_created_at TIMESTAMP_LTZ,
                              source_filename VARCHAR, source_file_row_number NUMBER)""");
        engine.execute("""
            CREATE PIPE raw_pipe AS
              COPY INTO raw (row_id, id, src, row_created_at, source_filename, source_file_row_number)
              FROM (SELECT row_ids.NEXTVAL, $1:id::VARCHAR, $1, CURRENT_TIMESTAMP(), METADATA$FILENAME,
                           METADATA$FILE_ROW_NUMBER
                    FROM @st/docs.json)
              FILE_FORMAT = (FORMAT_NAME = jf)""");
        engine.execute("ALTER PIPE raw_pipe REFRESH");
        assertEngineAnswer("1|x|1|docs.json|1|1 ;; 2|y|2|docs.json|2|1", """
            SELECT row_id, id, src:n::INT, source_filename, source_file_row_number,
                   (SELECT COUNT(DISTINCT row_created_at) FROM raw WHERE row_created_at IS NOT NULL)
            FROM raw ORDER BY row_id""");
    }

    @Test
    public void aFunctionOutsideTheListIsRefusedAsBefore() {
        engine.execute("CREATE TABLE t (id INT, name VARCHAR, loaded_at TIMESTAMP_LTZ)");
        assertAnswer("REFUSED SQL Compilation error: Function 'UPPER' not supported within a COPY", """
            COPY INTO t FROM (SELECT $1, UPPER($2), CURRENT_TIMESTAMP() FROM @st/rows.csv)
            FILE_FORMAT = (TYPE = 'CSV')""");
        assertAnswer("0", "SELECT COUNT(*) FROM t");
    }
}
