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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * An UPDATE's SET value, and a MERGE's, is a boolean expression as a select item is: NOT, EXISTS, NOT EXISTS, a
 * comparison, IN, IS NULL, BETWEEN, LIKE, AND and OR all write a BOOLEAN column; a value cut short after NOT, AND or
 * OR is refused at the token after it (live-verified).
 */
public class UpdateSetBooleanValueTest extends MeasuredCellsTestSupport {

    @BeforeEach
    public void createTables() {
        engine.execute("CREATE TABLE t (k INT, a INT, b BOOLEAN, s VARCHAR)");
        engine.execute("INSERT INTO t VALUES (1, 2, TRUE, 'x'), (NULL, 3, FALSE, 'y'), (2, 5, NULL, 'z')");
        engine.execute("CREATE TABLE i (k INT)");
        engine.execute("INSERT INTO i VALUES (1)");
    }

    @Test
    public void existsAndNotExistsAreSetValues() {
        engine.execute("UPDATE t SET b = NOT EXISTS (SELECT 1 FROM i WHERE i.k = t.k)");
        assertAnswer("1|false ;; 2|true ;; null|true", "SELECT k, b FROM t ORDER BY k");
        engine.execute("UPDATE t SET b = EXISTS (SELECT 1 FROM i WHERE i.k = t.k) WHERE k IS NOT NULL");
        assertAnswer("1|true ;; 2|false ;; null|true", "SELECT k, b FROM t ORDER BY k");
    }

    @Test
    public void notComparisonsAndConnectivesAreSetValues() {
        engine.execute("UPDATE t SET b = NOT b");
        assertAnswer("1|false ;; 2|null ;; null|true", "SELECT k, b FROM t ORDER BY k");
        engine.execute("UPDATE t SET b = a > 2 AND s <> 'z'");
        assertAnswer("1|false ;; 2|false ;; null|true", "SELECT k, b FROM t ORDER BY k");
        engine.execute("UPDATE t SET b = a IN (2, 5) OR k IS NULL, s = 'w' WHERE NOT b OR b IS NULL");
        assertAnswer("1|true|w ;; 2|true|w ;; null|true|y", "SELECT k, b, s FROM t ORDER BY k");
        engine.execute("UPDATE t SET b = k IS NULL");
        assertAnswer("1|false ;; 2|false ;; null|true", "SELECT k, b FROM t ORDER BY k");
        engine.execute("UPDATE t SET b = a BETWEEN 1 AND 3 AND NOT s LIKE 'x%'");
        assertAnswer("1|true ;; 2|false ;; null|true", "SELECT k, b FROM t ORDER BY k");
    }

    @Test
    public void aMergeSetValueIsABooleanExpression() {
        engine.execute("UPDATE t SET b = FALSE");
        engine.execute("""
            MERGE INTO t USING (SELECT 2 k) src ON t.k = src.k
            WHEN MATCHED THEN UPDATE SET b = a > 4 OR NOT EXISTS (SELECT 1 FROM i WHERE i.k = src.k)""");
        assertAnswer("1|false ;; 2|true ;; null|false", "SELECT k, b FROM t ORDER BY k");
    }

    @Test
    public void aValueCutShortIsRefusedAfterIt() {
        assertCells(new String[][] {
            {"UPDATE t SET b = NOT",
                "REFUSED SQL compilation error: | syntax error line 1 at position 20 unexpected '<EOF>'."},
            {"UPDATE t SET b = a AND",
                "REFUSED SQL compilation error: | syntax error line 1 at position 22 unexpected '<EOF>'."},
            {"UPDATE t SET b = a > 1 OR",
                "REFUSED SQL compilation error: | syntax error line 1 at position 25 unexpected '<EOF>'."},
            {"UPDATE t SET b = NOT, a = 1",
                "REFUSED SQL compilation error: | syntax error line 1 at position 20 unexpected ','."},
        });
    }
}
