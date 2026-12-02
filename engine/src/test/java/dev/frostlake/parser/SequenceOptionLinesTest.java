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
 * The lines a fault in a sequence's options is refused with (all live-verified): an option after the first that
 * does not read whole names its first token where no comma stands before it, and after a comma the comma, the '='
 * no value follows or the token after the name. A name where the number of the first INCREMENT or START is meant is
 * told twice. START WITH = 1 and INCREMENT BY = 2 take both words.
 */
public class SequenceOptionLinesTest extends MeasuredCellsTestSupport {

    @Test
    public void alterRunInWords() {
        engine.execute("CREATE SEQUENCE s1");
        engine.execute("CREATE TABLE t (a INT)");
        assertCells(new String[][] {
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 x y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT 2 x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 34 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET COMMENT = 'c' x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, ORDER x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 43 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 ORDER x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 42 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 x = 3",
                "REFUSED SQL compilation error: | invalid property 'x' for 'SEQUENCE'"},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 'x'",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected ''x''."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 3",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected '3'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 x y z",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT BY 2 x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 37 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT BY = 2 x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 39 unexpected 'x'."},
            {"ALTER SEQUENCE s1 INCREMENT = 2 x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 32 unexpected 'x'."},
            {"ALTER SEQUENCE s1 INCREMENT 2 x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 30 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET NOORDER x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 30 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET ORDER x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 28 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET COMMENT = 'c' x y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET COMMENT = 'c' INCREMENT = 2 x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 50 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 COMMENT = 'c' x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 50 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 (",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected '('."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 x;",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 x; SELECT 1",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 select",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'select'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 x (",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 x.y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 34 unexpected 'x'. | syntax"
                + " error line 1 at position 34 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 \"x\"",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected '\"x\"'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = -2 x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 37 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 23 unexpected '<EOF>'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 x,",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 x y;",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'x'."},
            {"ALTER SEQUENCE s1 UNSET COMMENT x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 32 unexpected 'x'."},
            {"ALTER SEQUENCE s1 RENAME TO s2 x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 25 unexpected 'TO'. | "
                + "syntax error line 1 at position 28 unexpected 's2'."},
            {"ALTER SEQUENCE IF EXISTS s1 SET INCREMENT = 2 x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 46 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 ORDER",
                "REFUSED SQL compilation error: | Invalid operation ALTER NOORDER SEQUENCE TO ORDER"},
        });
    }

    @Test
    public void alterOptionShapes() {
        engine.execute("CREATE SEQUENCE s1");
        assertCells(new String[][] {
            {"ALTER SEQUENCE s1 x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 19 unexpected '<EOF>'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 38 unexpected '<EOF>'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, x y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 35 unexpected ','."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 DEFAULT",
                "REFUSED SQL compilation error: | syntax error line 1 at position 43 unexpected '<EOF>'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 TABLE",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'TABLE'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 CASE x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'CASE'."},
            {"ALTER SEQUENCE s1 SET INCREMENT x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 32 unexpected 'x'. | syntax"
                + " error line 1 at position 32 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = x y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 34 unexpected 'x'. | syntax"
                + " error line 1 at position 34 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT BY x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 35 unexpected 'x'. | syntax"
                + " error line 1 at position 35 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 'a'",
                "REFUSED SQL compilation error: | syntax error line 1 at position 34 unexpected ''a''."},
            {"ALTER SEQUENCE s1 SET INCREMENT =",
                "REFUSED SQL compilation error: | syntax error line 1 at position 33 unexpected '<EOF>'."},
            {"ALTER SEQUENCE s1 SET INCREMENT",
                "REFUSED SQL compilation error: | syntax error line 1 at position 31 unexpected '<EOF>'."},
            {"ALTER SEQUENCE s1 SET COMMENT = 'c' \"x\" y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected '\"x\"'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 \"x\" = 1",
                "REFUSED SQL compilation error: | invalid property '\"x\"' for 'SEQUENCE'"},
            {"ALTER SEQUENCE s1 SET NOORDER x y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 30 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET NOORDER, x y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 29 unexpected ','."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 x\ny",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2\nx",
                "REFUSED SQL compilation error: | syntax error line 2 at position 0 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 COMMENT x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 44 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 INCREMENT x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'INCREMENT'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 START x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'START'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 $x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected '$x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 x 3",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 x 'a'",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET x y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 24 unexpected 'y'."},
            {"ALTER SEQUENCE s1 SET x = 1 y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 28 unexpected 'y'."},
            {"ALTER SEQUENCE s1 SET x = 1 y z",
                "REFUSED SQL compilation error: | syntax error line 1 at position 28 unexpected 'y'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 x; SELECT 1 +",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'x'. | syntax"
                + " error line 1 at position 49 unexpected '<EOF>'."},
            {"ALTER SEQUENCE s1 UNSET COMMENT, x y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 35 unexpected 'y'."},
            {"CREATE SEQUENCE s4 INCREMENT = 2 x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 33 unexpected 'x'."},
            {"CREATE SEQUENCE s4 INCREMENT = 2 x y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 33 unexpected 'x'."},
            {"CREATE SEQUENCE s4 INCREMENT = x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 31 unexpected 'x'. | syntax"
                + " error line 1 at position 31 unexpected 'x'."},
            {"CREATE SEQUENCE s4 INCREMENT = 2 \"x\"",
                "REFUSED SQL compilation error: | syntax error line 1 at position 33 unexpected '\"x\"'."},
            {"CREATE SEQUENCE s4 INCREMENT = 2 x; SELECT 1",
                "REFUSED SQL compilation error: | syntax error line 1 at position 33 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 x = 3 y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 42 unexpected 'y'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 x = y z",
                "REFUSED SQL compilation error: | syntax error line 1 at position 42 unexpected 'z'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 SET x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'SET'."},
        });
    }

    @Test
    public void alterOptionsAfterTheFirst() {
        engine.execute("CREATE SEQUENCE s1");
        assertCells(new String[][] {
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 CASE",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'CASE'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 DEFAULT x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'DEFAULT'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 INCREMENT",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'INCREMENT'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 INCREMENT 3",
                "REFUSED SQL compilation error: | duplicate property 'SEQUENCE_INCREMENT';"},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 INCREMENT =",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'INCREMENT'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 x =",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 x = ,",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, INCREMENT x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 37 unexpected 'INCREMENT'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, x =",
                "REFUSED SQL compilation error: | syntax error line 1 at position 39 unexpected '='."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 COMMENT",
                "REFUSED SQL compilation error: | syntax error line 1 at position 43 unexpected '<EOF>'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 COMMENT =",
                "REFUSED SQL compilation error: | syntax error line 1 at position 44 unexpected '='."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 COMMENT = x y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 48 unexpected 'y'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 COMMENT = 3",
                "REFUSED SQL compilation error: | invalid value [3] for parameter 'COMMENT'"},
            {"ALTER SEQUENCE s1 SET INCREMENT = TABLE",
                "REFUSED SQL compilation error: | syntax error line 1 at position 34 unexpected 'TABLE'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = \"x\"",
                "REFUSED SQL compilation error: | syntax error line 1 at position 34 unexpected '\"x\"'. | "
                + "syntax error line 1 at position 34 unexpected '\"x\"'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = select",
                "REFUSED SQL compilation error: | syntax error line 1 at position 34 unexpected 'select'."},
            {"ALTER SEQUENCE s1 SET START = x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 30 unexpected 'x'. | syntax"
                + " error line 1 at position 30 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, INCREMENT = x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 37 unexpected 'INCREMENT'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 INCREMENT = x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'INCREMENT'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = - x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'x'. | syntax"
                + " error line 1 at position 36 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2.5",
                "REFUSED SQL compilation error: | syntax error line 1 at position 34 unexpected '2.5'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, DEFAULT",
                "REFUSED SQL compilation error: | syntax error line 1 at position 44 unexpected '<EOF>'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, x 3",
                "REFUSED SQL compilation error: | syntax error line 1 at position 39 unexpected '3'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, x;",
                "REFUSED SQL compilation error: | syntax error line 1 at position 38 unexpected ';'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, ",
                "REFUSED SQL compilation error: | syntax error line 1 at position 37 unexpected '<EOF>'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, ,",
                "REFUSED SQL compilation error: | syntax error line 1 at position 37 unexpected ','."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, 3",
                "REFUSED SQL compilation error: | syntax error line 1 at position 37 unexpected '3'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2,, NOORDER",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected ','."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 x = 3, y z",
                "REFUSED SQL compilation error: | syntax error line 1 at position 41 unexpected ','."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 x = 3 y = ",
                "REFUSED SQL compilation error: | syntax error line 1 at position 42 unexpected 'y'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 NOORDER, COMMENT x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 43 unexpected ','."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 DEFAULT;",
                "REFUSED SQL compilation error: | syntax error line 1 at position 43 unexpected ';'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 x.y = 1",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 START 3 x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 44 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET DEFAULT",
                "REFUSED SQL compilation error: | syntax error line 1 at position 29 unexpected '<EOF>'."},
            {"ALTER SEQUENCE s1 SET DEFAULT x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 30 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 JOIN",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'JOIN'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 WHEN x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'WHEN'."},
            {"ALTER SEQUENCE s1 SET INCREMENT x = 3",
                "REFUSED SQL compilation error: | syntax error line 1 at position 32 unexpected 'x'."},
            {"CREATE SEQUENCE s6 INCREMENT = 2 DEFAULT",
                "REFUSED SQL compilation error: | syntax error line 1 at position 40 unexpected '<EOF>'."},
            {"CREATE SEQUENCE s6 INCREMENT = 2 CASE x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 33 unexpected 'CASE'."},
            {"CREATE SEQUENCE s6 INCREMENT = 2, x y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 32 unexpected ','."},
            {"CREATE SEQUENCE s6 INCREMENT = 2 INCREMENT x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 33 unexpected 'INCREMENT'."},
        });
    }

    @Test
    public void commasAndCreate() {
        engine.execute("CREATE SEQUENCE s1");
        assertCells(new String[][] {
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, x y = 1",
                "REFUSED SQL compilation error: | syntax error line 1 at position 35 unexpected ','."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, x TABLE",
                "REFUSED SQL compilation error: | syntax error line 1 at position 39 unexpected 'TABLE'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, x (",
                "REFUSED SQL compilation error: | syntax error line 1 at position 39 unexpected '('."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, x \"y\"",
                "REFUSED SQL compilation error: | syntax error line 1 at position 35 unexpected ','."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, x INCREMENT",
                "REFUSED SQL compilation error: | syntax error line 1 at position 39 unexpected 'INCREMENT'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, x ORDER",
                "REFUSED SQL compilation error: | syntax error line 1 at position 39 unexpected 'ORDER'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, x 'a'",
                "REFUSED SQL compilation error: | syntax error line 1 at position 39 unexpected ''a''."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, x.y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 38 unexpected '.'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, x,",
                "REFUSED SQL compilation error: | syntax error line 1 at position 35 unexpected ','."},
            {"ALTER SEQUENCE s1 SET COMMENT =",
                "REFUSED SQL compilation error: | syntax error line 1 at position 31 unexpected '<EOF>'."},
            {"ALTER SEQUENCE s1 SET x =",
                "REFUSED SQL compilation error: | syntax error line 1 at position 25 unexpected '<EOF>'."},
            {"ALTER SEQUENCE s1 SET x = ,",
                "REFUSED SQL compilation error: | syntax error line 1 at position 26 unexpected ','."},
            {"ALTER SEQUENCE s1 SET COMMENT = ,",
                "REFUSED SQL compilation error: | syntax error line 1 at position 32 unexpected ','."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 COMMENT = ,",
                "REFUSED SQL compilation error: | syntax error line 1 at position 44 unexpected '='."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, x = ,",
                "REFUSED SQL compilation error: | syntax error line 1 at position 39 unexpected '='."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, x = ;",
                "REFUSED SQL compilation error: | syntax error line 1 at position 39 unexpected '='."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, COMMENT",
                "REFUSED SQL compilation error: | syntax error line 1 at position 44 unexpected '<EOF>'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, COMMENT =",
                "REFUSED SQL compilation error: | syntax error line 1 at position 45 unexpected '='."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, COMMENT 3",
                "REFUSED SQL compilation error: | syntax error line 1 at position 45 unexpected '3'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, INCREMENT",
                "REFUSED SQL compilation error: | syntax error line 1 at position 37 unexpected 'INCREMENT'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, CASE y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 35 unexpected ','."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, TABLE y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 37 unexpected 'TABLE'."},
            {"ALTER SEQUENCE s1 SET NOORDER INCREMENT = x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 30 unexpected 'INCREMENT'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 COMMENT 3",
                "REFUSED SQL compilation error: | syntax error line 1 at position 44 unexpected '3'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 COMMENT;",
                "REFUSED SQL compilation error: | syntax error line 1 at position 43 unexpected ';'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 x = (1, 2) y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 47 unexpected 'y'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 x = -1 y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 43 unexpected 'y'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 x = a.b",
                "REFUSED SQL compilation error: | invalid property 'x' for 'SEQUENCE'"},
            {"ALTER SEQUENCE s1 INCREMENT = 2, x y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 31 unexpected ','."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 ORDER, x y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 41 unexpected ','."},
            {"ALTER SEQUENCE s1 SET INCREMENT x y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 32 unexpected 'x'. | syntax"
                + " error line 1 at position 32 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2 x; SELECT 1 x y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected 'x'. | syntax"
                + " error line 1 at position 50 unexpected 'y'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = 2, x y; SELECT 1 +",
                "REFUSED SQL compilation error: | syntax error line 1 at position 35 unexpected ','."},
            {"CREATE SEQUENCE s7 INCREMENT = 2 x =",
                "REFUSED SQL compilation error: | syntax error line 1 at position 33 unexpected 'x'."},
            {"CREATE SEQUENCE s7 INCREMENT = 2, x =",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected '='."},
            {"CREATE SEQUENCE s7 INCREMENT = 2 COMMENT",
                "REFUSED SQL compilation error: | syntax error line 1 at position 40 unexpected '<EOF>'."},
            {"CREATE SEQUENCE s7 INCREMENT = 2 COMMENT =",
                "REFUSED SQL compilation error: | syntax error line 1 at position 41 unexpected '='."},
            {"CREATE SEQUENCE s7 INCREMENT = 2, INCREMENT x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 34 unexpected 'INCREMENT'."},
            {"CREATE SEQUENCE s7 INCREMENT = 2, x 3",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected '3'."},
            {"CREATE SEQUENCE s7 INCREMENT = 2 x = 3 y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 39 unexpected 'y'."},
            {"CREATE SEQUENCE s7 WITH INCREMENT = 2, x y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 37 unexpected ','."},
            {"CREATE SEQUENCE s7 x y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 21 unexpected 'y'."},
            {"CREATE SEQUENCE s7 START x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 25 unexpected 'x'. | syntax"
                + " error line 1 at position 25 unexpected 'x'."},
            {"CREATE OR REPLACE SEQUENCE s7 INCREMENT = 2, x y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 43 unexpected ','."},
            {"CREATE SEQUENCE IF NOT EXISTS s7 INCREMENT = 2 DEFAULT;",
                "REFUSED SQL compilation error: | syntax error line 1 at position 54 unexpected ';'."},
            {"CREATE SEQUENCE s7 INCREMENT = 2 COMMENT = 'a' x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 47 unexpected 'x'."},
            {"CREATE SEQUENCE s7 INCREMENT = 2 COMMENT = 'a', x y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 46 unexpected ','."},
        });
    }

    @Test
    public void bothWords() {
        engine.execute("CREATE SEQUENCE s1");
        engine.execute("CREATE SEQUENCE s5 START WITH = 4 INCREMENT BY = 2");
        engine.execute("ALTER SEQUENCE s1 SET INCREMENT BY = 3");
        assertCells(new String[][] {
            {"SELECT s5.NEXTVAL",
                "4"},
            {"SELECT s1.NEXTVAL",
                "1"},
            {"CREATE SEQUENCE s6 START WITH = x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 32 unexpected 'x'. | syntax"
                + " error line 1 at position 32 unexpected 'x'."},
            {"CREATE SEQUENCE s6 START WITH = 1 INCREMENT BY = 2 x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 51 unexpected 'x'."},
            {"ALTER SEQUENCE s1 SET INCREMENT BY = 2, x y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 38 unexpected ','."},
            {"ALTER SEQUENCE s1 SET INCREMENT BY =",
                "REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected '<EOF>'."},
            {"ALTER SEQUENCE s1 SET INCREMENT BY BY 2",
                "REFUSED SQL compilation error: | syntax error line 1 at position 35 unexpected 'BY'."},
            {"ALTER SEQUENCE s1 SET INCREMENT = = 2",
                "REFUSED SQL compilation error: | syntax error line 1 at position 34 unexpected '='."},
        });
        if (!isLiveSnowflake()) {
            // A sequence read again in a later statement: the account answers the next value of one of several
            // caches, a hundred increments apart, and which one differs from run to run.
            assertCells(new String[][] {
                {"SELECT s5.NEXTVAL",
                    "6"},
            });
        }
    }
}
