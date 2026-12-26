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
 * The first token a syntax error names where a word is read as another part of the statement than its place suggests: a
 * second TERSE, a CASE that is an item's alias, a LIST standing as a query, a tag's name after a MODEL's UNSET TAG and
 * a stray word after a statement that is whole.
 */
public class FirstRefusedTokenTest extends MeasuredCellsTestSupport {

    @Test
    public void aSecondTerseIsRefused() {
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 11 unexpected 'TERSE'.",
            "SHOW TERSE TERSE INTEGRATIONS");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 11 unexpected 'TERSE'.",
            "SHOW TERSE TERSE TABLES");
    }

    @Test
    public void aBareCaseIsAnAlias() {
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 14 unexpected '2'.",
            "SELECT 1 CASE 2");
        assertEngineAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 14 unexpected '2'.",
            "SELECT a CASE 2 FROM t1");
        assertEngineAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 16 unexpected '<EOF>'.",
            "SELECT 1, CASE 2");
        assertEngineAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 17 unexpected '<EOF>'.",
            "SELECT 1 + CASE 2");
    }

    @Test
    public void aListingIsNoQuery() {
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 16 unexpected '@s'.",
            "WITH c AS (LIST @s) SELECT * FROM c");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 13 unexpected '@s'. | syntax error "
            + "line 1 at position 13 unexpected '@s'.",
            "SELECT (LIST @s)");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 18 unexpected '@s'.",
            "SELECT 1 IN (LIST @s)");
    }

    @Test
    public void aStrayWordIsNamed() {
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 33 unexpected '<EOF>'.",
            "EXPLAIN DESCRIBE ROLE PUBLIC junk");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 67 unexpected 'junk'.",
            "ALTER APPLICATION PACKAGE x ADD VERSION v USING '@s/p' LABEL = 'l' junk");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 24 unexpected 't'.",
            "ALTER MODEL m UNSET TAG t COMMENT");
        assertEngineAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 30 unexpected 'COMMENT'.",
            "ALTER WAREHOUSE w UNSET TAG t COMMENT");
    }
}
