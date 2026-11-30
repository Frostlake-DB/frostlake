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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A VARIANT key sorts in the VARIANT order - BOOLEAN, NUMBER, the timestamps, TIME, DATE, STRING, BINARY, OBJECT,
 * ARRAY, JSON null - and not by the text of its members, whatever carries a member on a row: a stored VARIANT
 * column holding typed scalars beside JSON values, and the values FLATTEN yields. A statement's ORDER BY, an
 * aggregate's WITHIN GROUP and a window's ORDER BY all sort so, ascending and descending (live-verified).
 */
public class VariantSortOrderTest extends MeasuredCellsTestSupport {

    private static final String FLATTENED =
        "TABLE(FLATTEN(INPUT => PARSE_JSON('[\"a\",true,5,\"!\",{\"k\":1},[2],false,-3]')))";

    @BeforeEach
    public void fill() {
        engine.execute("ALTER SESSION SET TIMEZONE = 'UTC'");
        engine.execute("CREATE OR REPLACE TABLE tw (id INT, v VARIANT)");
        engine.execute("INSERT INTO tw SELECT 1, TO_VARIANT('2020-01-01'::DATE)"
            + " UNION ALL SELECT 2, PARSE_JSON('\"2020-01-01\"') UNION ALL SELECT 3, TO_VARIANT('12:34:56'::TIME)"
            + " UNION ALL SELECT 4, PARSE_JSON('\"12:34:56\"')"
            + " UNION ALL SELECT 5, TO_VARIANT(TO_BINARY('CAFE','HEX')) UNION ALL SELECT 6, PARSE_JSON('\"CAFE\"')"
            + " UNION ALL SELECT 7, TO_VARIANT('2020-01-01 01:02:03'::TIMESTAMP_NTZ)"
            + " UNION ALL SELECT 10, PARSE_JSON('1') UNION ALL SELECT 11, PARSE_JSON('true')"
            + " UNION ALL SELECT 12, PARSE_JSON('{\"a\":1}') UNION ALL SELECT 13, PARSE_JSON('[1]')"
            + " UNION ALL SELECT 14, PARSE_JSON('null') UNION ALL SELECT 15, PARSE_JSON('\"zzz\"')"
            + " UNION ALL SELECT 16, PARSE_JSON('\"!\"') UNION ALL SELECT 17, TO_VARIANT('1999-01-01'::DATE)"
            + " UNION ALL SELECT 18, TO_VARIANT('00:00:01'::TIME)"
            + " UNION ALL SELECT 19, TO_VARIANT(TO_BINARY('00','HEX'))");
    }

    @Test
    public void aStoredVariantColumnSortsInTheVariantOrder() {
        assertCells(new String[][] {
            {"SELECT LISTAGG(id, ',') WITHIN GROUP (ORDER BY id) FROM (SELECT id FROM tw ORDER BY v, id LIMIT 6)",
                "3,7,10,11,17,18"},
            {"SELECT LISTAGG(id, ',') WITHIN GROUP (ORDER BY v, id) FROM tw",
                "11,10,7,18,3,17,1,16,4,2,6,15,19,5,12,13,14"},
            {"SELECT ARRAY_TO_STRING(ARRAY_AGG(id) WITHIN GROUP (ORDER BY v DESC, id), ',') FROM tw",
                "14,13,12,5,19,15,6,2,4,16,1,17,3,18,7,10,11"},
            {"SELECT LISTAGG(rn, ',') WITHIN GROUP (ORDER BY id)"
                + " FROM (SELECT id, ROW_NUMBER() OVER (ORDER BY v, id) rn FROM tw)",
                "7,10,5,9,14,11,3,2,1,15,16,17,12,8,6,4,13"},
        });
        assertAnswer("11 ;; 10 ;; 7 ;; 18 ;; 3 ;; 17 ;; 1 ;; 16 ;; 4 ;; 2 ;; 6 ;; 15 ;; 19 ;; 5 ;; 12 ;; 13 ;; 14",
            "SELECT id FROM tw ORDER BY v, id");
        assertAnswer("14 ;; 13 ;; 12 ;; 5 ;; 19 ;; 15 ;; 6 ;; 2 ;; 4 ;; 16 ;; 1 ;; 17 ;; 3 ;; 18 ;; 7 ;; 10 ;; 11",
            "SELECT id FROM tw ORDER BY v DESC, id");
    }

    @Test
    public void theValuesFlattenYieldsSortInTheVariantOrder() {
        assertCells(new String[][] {
            {"SELECT LISTAGG(TO_JSON(value), ' ; ') WITHIN GROUP (ORDER BY value) FROM " + FLATTENED,
                "false ; true ; -3 ; 5 ; \"!\" ; \"a\" ; {\"k\":1} ; [2]"},
        });
        assertAnswer("6 ;; 1 ;; 7 ;; 2 ;; 3 ;; 0 ;; 4 ;; 5", "SELECT index FROM " + FLATTENED + " ORDER BY value, index");
        assertAnswer("false ;; true ;; -3 ;; 5 ;; \"!\" ;; \"a\" ;; {\"k\":1} ;; [2]",
            "SELECT TO_JSON(value) FROM " + FLATTENED + " ORDER BY value");
        assertAnswer("[2] ;; {\"k\":1} ;; \"a\" ;; \"!\" ;; 5 ;; -3 ;; true ;; false",
            "SELECT TO_JSON(f.value) FROM " + FLATTENED + " f ORDER BY f.value DESC");
    }
}
