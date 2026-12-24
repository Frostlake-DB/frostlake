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

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A staged JSON file of many records: every record is read, and a fault that stands after thousands of them is
 * placed by its line, its character and the line its row starts on as one after two records is - whether each
 * record keeps to a line, runs across several, or is a bare number.
 */
public class StagedJsonManyRecordsTest extends MeasuredCellsTestSupport {

    private static final int MANY = 20000;

    @Override
    protected void setupTest() {
        engine.execute("CREATE STAGE st");
        engine.execute("CREATE FILE FORMAT jf TYPE = JSON");
    }

    private String read(final String name, final String content, final String select) {
        stageLocalFile("st", name + ".json", content);
        return answer("SELECT " + select + " FROM @st/" + name + ".json (FILE_FORMAT => 'jf')")
            .replaceAll("stages/[^/']+/", "stages/<id>/");
    }

    @Test
    public void everyRecordOfALongFileIsRead() {
        final StringBuilder file = new StringBuilder();
        for (int i = 0; i < MANY; i++) {
            file.append("{\"a\":").append(i).append("}\n");
        }
        assertEquals("20000|0|19999|20000",
            read("long", file.toString(), "COUNT(*), MIN($1:a::INT), MAX($1:a::INT), MAX(METADATA$FILE_ROW_NUMBER)"));
    }

    @Test
    public void aFaultAfterManyRecordsNamesItsLineAndItsRow() {
        final StringBuilder file = new StringBuilder();
        for (int i = 0; i < MANY; i++) {
            file.append("{\"a\":").append(i).append("}\n");
        }
        file.append("{\"a\":");
        assertEquals("REFUSED Error parsing JSON: incomplete object value |   File 'stages/<id>/cut.json', line 20001,"
            + " character 6 |   Row 20000 starts at line 20000, column $1", read("cut", file.toString(), "TO_JSON($1)"));
    }

    @Test
    public void aFaultAmongRecordsThatRunAcrossLinesNamesItsLineAndItsRow() {
        final StringBuilder file = new StringBuilder();
        for (int i = 0; i < MANY; i++) {
            file.append("{\n \"a\": ").append(i).append("\n}\n");
        }
        file.append("{\n \"b\": 1,\n \"b\": 2\n}\n");
        assertEquals("REFUSED Error parsing JSON: duplicate object attribute \"b\" |   File 'stages/<id>/spread.json',"
            + " line 60003, character 4 |   Row 20000 starts at line 60000, column $1",
            read("spread", file.toString(), "TO_JSON($1)"));
    }

    @Test
    public void aFaultAfterManyBareNumbersNamesItsLineAndItsRow() {
        final StringBuilder file = new StringBuilder();
        for (int i = 0; i < MANY; i++) {
            file.append(i).append('\n');
        }
        file.append("[1 2]\n");
        assertEquals("REFUSED Error parsing JSON: missing comma |   File 'stages/<id>/numbers.json', line 20001,"
            + " character 4 |   Row 20000, column $1", read("numbers", file.toString(), "TO_JSON($1)"));
    }
}
