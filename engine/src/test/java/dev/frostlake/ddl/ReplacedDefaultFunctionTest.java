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
 * A column DEFAULT calls the SQL function its name reaches when a row is filled. One replaced by a function no default
 * takes - a handler's, or a SQL function that calls one - is refused there as CREATE TABLE refuses it, and a row that
 * gives the column its value is written.
 */
public class ReplacedDefaultFunctionTest extends MeasuredCellsTestSupport {

    private static final String REFUSED = "REFUSED SQL compilation error: | Invalid column default expression ";

    @Override
    protected void setupTest() {
        engine.execute("CREATE FUNCTION handled(x INT) RETURNS INT LANGUAGE JAVA HANDLER = 'A.f' AS"
            + " 'class A { public static int f(int x) { return x; } }'");
        engine.execute("CREATE FUNCTION given() RETURNS INT AS '1'");
        engine.execute("CREATE TABLE dd (a INT, b INT DEFAULT given() + 1)");
        engine.execute("INSERT INTO dd (a) VALUES (1)");
    }

    @Test
    public void aFunctionThatNowReachesAHandlerIsRefusedWhereTheDefaultCallsIt() {
        engine.execute("CREATE OR REPLACE FUNCTION given() RETURNS INT AS 'handled(1)'");
        final String refused = REFUSED + "[(HANDLED(1)) + 1]";
        assertEngineAnswer(refused, "CREATE TABLE other (b INT DEFAULT given() + 1)");
        assertEngineAnswer(refused, "INSERT INTO dd (a) VALUES (2)");
        assertEngineAnswer(refused, "INSERT INTO dd (a, b) VALUES (2, 5), (3, DEFAULT)");
        assertEngineAnswer(refused, "MERGE INTO dd USING (SELECT 9 AS z) s ON dd.a = s.z"
            + " WHEN NOT MATCHED THEN INSERT (a) VALUES (s.z)");
        assertEngineAnswer("1", "INSERT INTO dd (a, b) VALUES (4, 5)");
        assertEngineAnswer("1|2 ;; 4|5", "SELECT * FROM dd ORDER BY a");
        // Anywhere else the function answers.
        assertEngineAnswer("1", "SELECT given()");
    }

    @Test
    public void aHandlersFunctionInItsPlaceIsRefused() {
        engine.execute("CREATE OR REPLACE FUNCTION given() RETURNS INT LANGUAGE JAVA HANDLER = 'A.f' AS"
            + " 'class A { public static int f() { return 3; } }'");
        assertEngineAnswer(REFUSED + "[GIVEN() + 1]", "INSERT INTO dd (a) VALUES (2)");
        engine.execute("CREATE OR REPLACE FUNCTION given() RETURNS INT AS '20'");
        assertEngineAnswer("1", "INSERT INTO dd (a) VALUES (3)");
        assertEngineAnswer("1|2 ;; 3|21", "SELECT * FROM dd ORDER BY a");
    }
}
