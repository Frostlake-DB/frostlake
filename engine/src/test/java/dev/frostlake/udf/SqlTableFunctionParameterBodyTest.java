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
package dev.frostlake.udf;

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A SQL table function's body is judged against its RETURNS TABLE at CREATE with the function's parameters in scope,
 * each typed as declared and winning over a same-named column: a body reading a parameter is refused for the column
 * count or a column's type as any other is (live-verified).
 */
public class SqlTableFunctionParameterBodyTest extends MeasuredCellsTestSupport {

    @BeforeEach
    public void source() {
        engine.execute("CREATE OR REPLACE TABLE gdc_t (asset_key VARCHAR, collection VARCHAR)");
    }

    @Test
    public void aBodyReadingItsParametersIsJudged() {
        assertCells(new String[][] {
            {"CREATE OR REPLACE FUNCTION tf1(p DATE) RETURNS TABLE (a INT) AS 'SELECT p'",
                "REFUSED Declared return type 'NUMBER(38,0)' for column 'A' is incompatible with actual return type"
                    + " 'DATE'"},
            {"CREATE OR REPLACE FUNCTION tf2(p VARCHAR) RETURNS TABLE (a VARCHAR, b INT) AS 'SELECT p'",
                "REFUSED Mismatch between declared return signature column count (2) and actual column count (1)"},
            {"CREATE OR REPLACE FUNCTION tf4(s VARCHAR, inc ARRAY) RETURNS TABLE (asset_key INT) AS 'SELECT"
                + " asset_key FROM gdc_t g WHERE g.collection = s AND ARRAY_SIZE(inc) > 0'",
                "REFUSED Declared return type 'NUMBER(38,0)' for column 'ASSET_KEY' is incompatible with actual"
                    + " return type 'VARCHAR(16777216)'"},
            {"CREATE OR REPLACE FUNCTION tf5(n INT) RETURNS TABLE (a DATE) AS 'SELECT n + 1'",
                "REFUSED Declared return type 'DATE' for column 'A' is incompatible with actual return type"
                    + " 'NUMBER(38,0)'"},
            {"CREATE OR REPLACE FUNCTION tf7(asset_key DATE) RETURNS TABLE (a VARCHAR) AS 'SELECT asset_key FROM"
                + " gdc_t'",
                "REFUSED Declared return type 'VARCHAR(134217728)' for column 'A' is incompatible with actual return"
                    + " type 'DATE'"},
            {"CREATE OR REPLACE FUNCTION tf3(s VARCHAR, inc ARRAY) RETURNS TABLE (asset_key VARCHAR) AS 'SELECT"
                + " asset_key FROM gdc_t g WHERE g.collection = s AND ARRAY_SIZE(inc) > 0'",
                "Function TF3 successfully created."},
        });
    }
}
