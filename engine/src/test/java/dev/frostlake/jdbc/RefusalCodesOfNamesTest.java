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

package dev.frostlake.jdbc;

import java.sql.SQLException;
import org.junit.jupiter.api.Test;

/**
 * The codes and places of refusals read through a driver: a window call outside its clauses, a bind given no value, a
 * result named by a column, a dynamic table read before its first refresh and a SHOW's page size.
 */
public class RefusalCodesOfNamesTest extends CodedAnswersTestSupport {

    @Test
    public void windowCalls() throws SQLException {
        statement.execute("CREATE OR REPLACE TABLE fy (id INT, s VARCHAR, b BOOLEAN)");
        assertAnswer("2063|42601|SQL compilation error: | Window function [SUM(TO_NUMBER(FY.S)) OVER ()] appears outside of "
            + "SELECT, QUALIFY, and ORDER BY clauses.",
            "SELECT id FROM fy WHERE SUM(s::INT) OVER () > 1");
        assertAnswer("2024|42601|SQL compilation error: | [SUM(TO_NUMBER(M)) OVER ()] is not a valid order by expression",
            "SELECT MAX(s) AS m FROM fy GROUP BY b ORDER BY SUM(m::INT) OVER ()");
        assertAnswer("2024|42601|SQL compilation error: | [SUM(M) OVER ()] is not a valid order by expression",
            "SELECT MAX(id) AS m FROM fy GROUP BY b ORDER BY SUM(m::INT) OVER ()");
    }

    @Test
    public void namesAndBinds() throws SQLException {
        assertAnswer("2129|42601|SQL compilation error: error line 1 at position 25 | Bind variable for object \"1\" AS 1 not "
            + "set",
            "SELECT * FROM IDENTIFIER(?)");
        assertAnswer("1095|22023|SQL compilation error: error line 1 at position 33 | Invalid result query ID, found 'q'",
            "SELECT $1 FROM TABLE(RESULT_SCAN(q))");
        assertAnswer("1095|22023|Uncaught exception of type 'STATEMENT_ERROR' on line 1 at position 50 : SQL compilation "
            + "error: error line 1 at position 41 | Invalid result query ID, found 'q'",
            "SELECT 7 AS a ->> SELECT LAST_QUERY_ID() AS q ->> SELECT (SELECT $1 FROM TABLE(RESULT_SCAN(q))) FROM $2");
    }

    @Test
    public void timeSliceOfAnOffsetTimestamp() throws SQLException {
        assertEngineAnswer("2016|22000|SQL compilation error: | Function TIME_SLICE does not support TIMESTAMP_TZ(9) argument type",
            "SELECT TIME_SLICE('2024-01-04 10:00 +01:00'::TIMESTAMP_TZ, 1, 'HOUR')");
    }

    @Test
    public void listings() throws SQLException {
        assertAnswer("1003|42000|SQL compilation error: | syntax error line 1 at position 37 unexpected '<EOF>'.",
            "SHOW COMPUTE POOLS IN ACCOUNT ACCOUNT");
        assertAnswer("1003|42000|SQL compilation error: | syntax error line 1 at position 40 unexpected '<EOF>'.",
            "SHOW MANAGED ACCOUNTS IN ACCOUNT ACCOUNT");
        assertAnswer("906|42000|SQL compilation error: account identifier 'X.Y.Z' has too many qualifiers",
            "SHOW COMPUTE POOLS IN x.y.z");
        assertAnswer("906|42000|SQL compilation error: account identifier 'X.Y.Z' has too many qualifiers",
            "SHOW MANAGED ACCOUNTS IN x.y.z");
        assertEngineAnswer("",
            "SHOW TERSE COMPUTE POOLS");
        assertEngineAnswer("",
            "SHOW COMPUTE POOLS HISTORY");
        assertAnswer("90037|22023|page size \"0\" must be greater than 0 in limit clause",
            "SHOW TABLES LIMIT 0");
        assertAnswer("90154|22000|The LIMIT value for SHOW commands cannot exceed 10,000.",
            "SHOW TABLES LIMIT 100000");
    }
}
