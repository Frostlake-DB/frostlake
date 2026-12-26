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

package dev.frostlake.query;

import org.junit.jupiter.api.Test;

/**
 * An IN over a subquery with a VARIANT on either side answers as the comparison of the value with each member does,
 * whether its members are hashed or compared one by one: a VARIANT holding a string among texts by its content,
 * neither case nor a blank ignored; a VARIANT holding a number among numbers by its value; a NULL member leaving a
 * miss unknown; and a member the value cannot be compared with refusing the statement.
 */
public class InSubqueryVariantMembershipTest extends MeasuredCellsTestSupport {

    private static final String TEXTS = "id IN (101, 102, 103, 107, 109, 113, 121, 122)";

    private static final String NUMBERS = "id IN (104, 105, 115, 116, 120, 123)";

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE tx(id INT, s VARCHAR)");
        engine.execute("""
            INSERT INTO tx VALUES (1, 'abc'), (2, 'ABC'), (3, 'abc '), (4, '1'), (5, '1.0'), (6, ' 1'), (7, 'true'),
              (8, 'TRUE'), (9, 'null'), (10, '[1,2]'), (11, '{"a":1}'), (12, ''), (13, NULL), (14, '1.5'),
              (15, '12345678901234567890'), (16, '0.1'), (17, '1e+20'), (18, '0'), (19, '-0'), (20, '12'), (21, 'x'),
              (22, 'abc')""");
        engine.execute("CREATE TABLE va(id INT, v VARIANT)");
        engine.execute("""
            INSERT INTO va
            SELECT 101, PARSE_JSON('"abc"') UNION ALL SELECT 102, TO_VARIANT('ABC')
            UNION ALL SELECT 103, PARSE_JSON('"abc "') UNION ALL SELECT 104, PARSE_JSON('1')
            UNION ALL SELECT 105, PARSE_JSON('1.0') UNION ALL SELECT 106, TO_VARIANT(1::FLOAT)
            UNION ALL SELECT 107, PARSE_JSON('"1"') UNION ALL SELECT 108, PARSE_JSON('true')
            UNION ALL SELECT 109, PARSE_JSON('"true"') UNION ALL SELECT 110, PARSE_JSON('null')
            UNION ALL SELECT 111, PARSE_JSON('[1, 2]') UNION ALL SELECT 112, PARSE_JSON('{"a": 1}')
            UNION ALL SELECT 113, PARSE_JSON('""') UNION ALL SELECT 114, NULL
            UNION ALL SELECT 115, TO_VARIANT(1.5::NUMBER(3,1)) UNION ALL SELECT 116, PARSE_JSON('12345678901234567890')
            UNION ALL SELECT 117, TO_VARIANT(0.1::FLOAT) UNION ALL SELECT 118, PARSE_JSON('1e20')
            UNION ALL SELECT 119, PARSE_JSON('-0.0') UNION ALL SELECT 121, PARSE_JSON('"x"')
            UNION ALL SELECT 122, PARSE_JSON('"abc"') UNION ALL SELECT 123, PARSE_JSON('0')""");
        engine.execute("INSERT INTO va SELECT 120, 12");
        engine.execute("CREATE TABLE nu(id INT, n NUMBER(38,2))");
        engine.execute("""
            INSERT INTO nu VALUES (201, 1), (202, 1.5), (203, 0), (204, 12), (205, NULL), (206, 0.1),
              (207, 12345678901234567890), (208, 1)""");
        engine.execute("CREATE TABLE fl(id INT, n FLOAT)");
        engine.execute("""
            INSERT INTO fl SELECT 301, 1::FLOAT UNION ALL SELECT 302, 0.1::FLOAT UNION ALL SELECT 303, -0.0::FLOAT
            UNION ALL SELECT 304, 'NaN'::FLOAT UNION ALL SELECT 305, 1e20::FLOAT UNION ALL SELECT 306, NULL
            UNION ALL SELECT 307, 1.5::FLOAT""");
    }

    /** Asserts the ids of the rows of {@code from} a filter keeps, as the engine answers today. */
    private void assertIds(final String expected, final String from) {
        assertEngineAnswer(expected, "SELECT ARRAY_TO_STRING(ARRAY_SORT(ARRAY_AGG(x.id::VARCHAR)), ' ') FROM " + from);
    }

    @Test
    public void aVariantHoldingAStringAmongTexts() {
        assertIds("1 12 2 21 22 3 4 7", "tx x WHERE x.s IN (SELECT v FROM va WHERE " + TEXTS + ")");
        assertIds("10 11 14 15 16 17 18 19 20 5 6 8 9",
            "tx x WHERE x.s NOT IN (SELECT v FROM va WHERE " + TEXTS + ")");
        assertIds("101 102 103 107 109 113 121 122", "va x WHERE x.v IN (SELECT v FROM va WHERE " + TEXTS + ")");
        assertIds("104 105 106 108 110 111 112 115 116 117 118 119 120 123",
            "va x WHERE x.v NOT IN (SELECT v FROM va WHERE " + TEXTS + ")");
        assertIds("101 102 103 107 109 113 121 122", "va x WHERE " + TEXTS + " AND x.v IN (SELECT s FROM tx)");
        assertIds("", "va x WHERE " + TEXTS + " AND x.v NOT IN (SELECT s FROM tx WHERE s IS NOT NULL)");
        // A NULL member leaves every miss unknown.
        assertEngineAnswer("10:null 11:null 12:true 13:null 14:null 15:null 16:null 17:null 18:null 19:null 1:true "
            + "20:null 21:true 22:true 2:true 3:true 4:true 5:null 6:null 7:true 8:null 9:null",
            "SELECT ARRAY_TO_STRING(ARRAY_SORT(ARRAY_AGG(x.id::VARCHAR || ':' || COALESCE((x.s IN (SELECT v FROM va"
                + " WHERE " + TEXTS + " OR id = 114))::VARCHAR, 'null'))), ' ') FROM tx x");
    }

    @Test
    public void aVariantHoldingANumberAmongNumbers() {
        assertIds("201 202 203 204 207 208", "nu x WHERE x.n IN (SELECT v FROM va WHERE " + NUMBERS + ")");
        assertIds("206", "nu x WHERE x.n NOT IN (SELECT v FROM va WHERE " + NUMBERS + ")");
        assertIds("", "nu x WHERE x.n NOT IN (SELECT v FROM va WHERE " + NUMBERS + " OR id = 114)");
        assertIds("301 303 307", "fl x WHERE x.n IN (SELECT v FROM va WHERE " + NUMBERS + ")");
        assertIds("104 105 106 115 116 119 120 123", "va x WHERE x.v IN (SELECT v FROM va WHERE " + NUMBERS + ")");
        assertIds("104 105 115 116 120 123", "va x WHERE " + NUMBERS + " AND x.v IN (SELECT n FROM nu)");
        assertIds("", "va x WHERE " + NUMBERS + " AND x.v NOT IN (SELECT n FROM nu WHERE n IS NOT NULL)");
        assertIds("104 105 115 123", "va x WHERE " + NUMBERS + " AND x.v IN (SELECT n FROM fl WHERE n IS NOT NULL)");
        // A FLOAT among the members, or among the values, is compared member by member.
        assertIds("201 202 203 204 206 207 208",
            "nu x WHERE x.n IN (SELECT v FROM va WHERE " + NUMBERS + " OR id IN (106, 117, 118, 119))");
        assertIds("104 105 106 115 116 117 118 119 120 123",
            "va x WHERE x.v IN (SELECT v FROM va WHERE " + NUMBERS + " OR id IN (106, 117, 118, 119))");
    }

    @Test
    public void membersOfEveryKind() {
        assertIds("101 102 103 104 105 106 107 108 109 110 111 112 113 115 116 117 118 119 120 121 122 123",
            "va x WHERE x.v IN (SELECT v FROM va)");
        assertIds("", "nu x WHERE x.n IN (SELECT v FROM va WHERE " + TEXTS + ")");
        assertIds("201 202 203 204 206 207 208", "nu x WHERE x.n NOT IN (SELECT v FROM va WHERE " + TEXTS + ")");
        assertIds("", "va x WHERE " + TEXTS + " AND x.v IN (SELECT n FROM nu)");
        // A number a VARIANT holds is no number a text is read as: the members are compared as an equality compares them.
        final String texts = "1 10 11 12 14 15 16 17 18 2 20 21 22 3 4 7 9";
        assertIds(texts, "tx x WHERE x.s IN (SELECT v FROM va)");
        assertIds(texts, "(SELECT DISTINCT t.id FROM tx t JOIN va ON t.s = va.v) x");
        final String variants = "101 102 103 104 105 106 107 108 109 110 111 112 113 115 116 117 118 119 120 121 122 123";
        assertIds(variants, "va x WHERE x.v IN (SELECT s FROM tx)");
        assertIds(variants, "(SELECT DISTINCT va.id FROM va JOIN tx t ON va.v = t.s) x");
    }
}
