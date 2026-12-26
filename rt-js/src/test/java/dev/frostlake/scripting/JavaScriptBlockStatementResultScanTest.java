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
package dev.frostlake.scripting;

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.Test;

/**
 * A JavaScript procedure scanning the query ID of a CTAS its calling SQL procedure ran just before reads the CTAS's
 * status line, as it reads an INSERT's counts (live-verified).
 */
public class JavaScriptBlockStatementResultScanTest extends MeasuredCellsTestSupport {

    @Test
    public void scanOfAProcedureStatementsStatus() {
        answer("CREATE OR REPLACE TABLE rs_t (x INT)");
        answer("INSERT INTO rs_t VALUES (1), (2)");
        answer("CREATE OR REPLACE PROCEDURE rs_scan(QID VARCHAR) RETURNS VARIANT LANGUAGE JAVASCRIPT EXECUTE AS CALLER"
            + " AS $$ try { var rs = snowflake.createStatement({sqlText: \"SELECT * FROM TABLE(RESULT_SCAN('\" + QID"
            + " + \"'))\"}).execute(); rs.next(); return {\"v\": rs.getColumnValue(1)}; }"
            + " catch (e) { return {\"error\": e.toString()}; } $$");
        answer("CREATE OR REPLACE PROCEDURE rs_ctas() RETURNS VARCHAR LANGUAGE SQL AS $$ DECLARE r VARIANT; BEGIN"
            + " CREATE OR REPLACE TEMPORARY TABLE rs_tmp_t AS SELECT x FROM rs_t; r := (CALL rs_scan(LAST_QUERY_ID()));"
            + " RETURN COALESCE(r:v::VARCHAR, r:error::VARCHAR); END; $$");
        answer("CREATE OR REPLACE PROCEDURE rs_insert() RETURNS VARCHAR LANGUAGE SQL AS $$ DECLARE r VARIANT; BEGIN"
            + " INSERT INTO rs_t VALUES (3); r := (CALL rs_scan(LAST_QUERY_ID()));"
            + " RETURN COALESCE(r:v::VARCHAR, r:error::VARCHAR); END; $$");
        assertAnswer("Table RS_TMP_T successfully created.", "CALL rs_ctas()");
        assertAnswer("1", "CALL rs_insert()");
    }
}
