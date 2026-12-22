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
 * A group key written beside a window call in one select item or in the QUALIFY of a grouped query reads the group's
 * key, whether or not the select list also projects it (the first cell live-verified). Under grouping sets a row of
 * a set that rolls the key up reads it as NULL.
 */
public class GroupKeyBesideWindowTest extends MeasuredCellsTestSupport {

    @Override
    protected void setupTest() {
        engine.execute("CREATE OR REPLACE TABLE g (dept VARCHAR, sal INT)");
        engine.execute("INSERT INTO g VALUES ('a', 1), ('a', 3), ('b', 5), (NULL, 7)");
    }

    @Test
    public void aKeyTheSelectListDoesNotProject() {
        assertAnswer("a3 ;; b1 ;; null",
            "SELECT dept || RANK() OVER (ORDER BY COUNT(*)) FROM g GROUP BY dept ORDER BY 1");
        assertEngineAnswer("a1 ;; b2 ;; null",
            "SELECT dept || RANK() OVER (ORDER BY dept) FROM g GROUP BY dept ORDER BY 1");
        assertEngineAnswer("A-1 ;; B-2 ;; null",
            "SELECT UPPER(dept) || '-' || ROW_NUMBER() OVER (ORDER BY dept) FROM g GROUP BY dept ORDER BY 1");
        assertEngineAnswer("a16 ;; b16 ;; null",
            "SELECT dept || SUM(SUM(sal)) OVER () FROM g GROUP BY dept ORDER BY 1");
        assertEngineAnswer("0 ;; 0 ;; 3",
            "SELECT IFF(dept = 'a', RANK() OVER (ORDER BY COUNT(*)), 0) FROM g GROUP BY dept ORDER BY 1");
    }

    @Test
    public void aKeyOfAJoinedRelation() {
        assertEngineAnswer("a1 ;; b2 ;; null", """
            SELECT g.dept || ROW_NUMBER() OVER (ORDER BY g.dept) FROM g JOIN g h ON g.sal = h.sal
            GROUP BY g.dept ORDER BY 1""");
    }

    @Test
    public void anAliasAndAnAggregateBesideTheCallReadAsBefore() {
        assertEngineAnswer("A|A3 ;; B|B1 ;; null|null",
            "SELECT UPPER(dept) u, u || RANK() OVER (ORDER BY COUNT(*)) FROM g GROUP BY dept ORDER BY 1");
        assertEngineAnswer("2 ;; 2 ;; 5",
            "SELECT COUNT(*) + RANK() OVER (ORDER BY COUNT(*)) FROM g GROUP BY dept ORDER BY 1");
    }

    @Test
    public void aNameThatIsNoKeyIsStillRefused() {
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 7 | invalid identifier 'NOSUCH'",
            "SELECT nosuch || RANK() OVER (ORDER BY COUNT(*)) FROM g GROUP BY dept");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 7 | 'G.SAL' in select clause is neither "
            + "an aggregate nor in the group by clause.",
            "SELECT sal || RANK() OVER (ORDER BY COUNT(*)) FROM g GROUP BY dept");
    }

    @Test
    public void aKeyRolledUpReadsNullOnItsSetsRows() {
        for (final String grouping : new String[] {"ROLLUP (dept)", "CUBE (dept)", "GROUPING SETS ((dept), ())"}) {
            assertEngineAnswer("a3 ;; b1 ;; null ;; null",
                "SELECT dept || RANK() OVER (ORDER BY COUNT(*), dept) FROM g GROUP BY " + grouping + " ORDER BY 1");
        }
        assertEngineAnswer("a-1-1 ;; a-3-2 ;; b-5-3 ;; null ;; null ;; null ;; null ;; null", """
            SELECT dept || '-' || sal || '-' || RANK() OVER (ORDER BY COUNT(*), dept, sal) FROM g
            GROUP BY ROLLUP (dept, sal) ORDER BY 1""");
        assertEngineAnswer("b1 ;; x2 ;; a3 ;; x4", """
            SELECT NVL(dept, 'x') || RANK() OVER (ORDER BY COUNT(*), dept) FROM g GROUP BY ROLLUP (dept)
            ORDER BY COUNT(*), dept""");
        assertEngineAnswer("1 ;; 2 ;; 3 ;; 5",
            "SELECT GROUPING(dept) + RANK() OVER (ORDER BY COUNT(*), dept) FROM g GROUP BY ROLLUP (dept) ORDER BY 1");
    }

    @Test
    public void aKeyWrittenAsAnExpressionIsRolledUpToo() {
        assertEngineAnswer("A3 ;; B1 ;; null ;; null", """
            SELECT UPPER(dept) || RANK() OVER (ORDER BY COUNT(*), UPPER(dept)) FROM g GROUP BY ROLLUP (UPPER(dept))
            ORDER BY 1""");
        assertEngineAnswer("A3 ;; B1 ;; null",
            "SELECT UPPER(dept) || RANK() OVER (ORDER BY COUNT(*)) FROM g GROUP BY UPPER(dept) ORDER BY 1");
    }

    @Test
    public void aQualifyReadsAKeyTheSelectListDoesNotProject() {
        assertEngineAnswer("2",
            "SELECT COUNT(*) FROM g GROUP BY dept QUALIFY dept || RANK() OVER (ORDER BY COUNT(*)) = 'a3'");
        assertEngineAnswer("2",
            "SELECT COUNT(*) FROM g GROUP BY dept QUALIFY dept = 'a' AND RANK() OVER (ORDER BY COUNT(*)) = 3");
        assertEngineAnswer("a|2",
            "SELECT dept, COUNT(*) FROM g GROUP BY dept QUALIFY dept || RANK() OVER (ORDER BY COUNT(*)) = 'a3'");
        assertEngineAnswer("2", """
            SELECT COUNT(*) FROM g GROUP BY UPPER(dept)
            QUALIFY UPPER(dept) || RANK() OVER (ORDER BY COUNT(*)) = 'A3'""");
        assertEngineAnswer("2", """
            SELECT COUNT(*) FROM g JOIN g h ON g.sal = h.sal GROUP BY g.dept
            QUALIFY g.dept || RANK() OVER (ORDER BY COUNT(*)) = 'a3'""");
    }

    @Test
    public void aQualifyReadsAKeyBesideTheSelectListsItems() {
        assertEngineAnswer("2", """
            SELECT COUNT(*) c FROM g GROUP BY dept
            QUALIFY dept = 'a' AND c + RANK() OVER (ORDER BY dept) >= 3""");
        assertEngineAnswer("5", """
            SELECT MAX(sal) FROM g GROUP BY dept
            QUALIFY dept = 'b' AND MAX(sal) + RANK() OVER (ORDER BY dept) = 7""");
    }

    @Test
    public void aQualifyReadsARolledUpKeyAsNull() {
        assertEngineAnswer("2", """
            SELECT COUNT(*) FROM g GROUP BY ROLLUP (dept)
            QUALIFY dept || RANK() OVER (ORDER BY COUNT(*), dept) = 'a3'""");
        assertEngineAnswer("1 ;; 4", """
            SELECT COUNT(*) FROM g GROUP BY ROLLUP (dept)
            QUALIFY dept IS NULL AND RANK() OVER (ORDER BY COUNT(*), dept) > 0 ORDER BY 1""");
        assertEngineAnswer("4", """
            SELECT COUNT(*) FROM g GROUP BY ROLLUP (dept)
            QUALIFY GROUPING(dept) = 1 AND RANK() OVER (ORDER BY COUNT(*), dept) > 0""");
    }

    /** A column that is no key is refused in a QUALIFY as it is in a HAVING, before any row is read. */
    @Test
    public void aQualifyRefusesAColumnThatIsNoKey() {
        final String refused = "REFUSED SQL compilation error: | [G.SAL] is not a valid group by expression";
        assertEngineAnswer(refused,
            "SELECT COUNT(*) FROM g GROUP BY dept QUALIFY sal + RANK() OVER (ORDER BY COUNT(*)) > 1");
        assertEngineAnswer(refused, """
            SELECT dept, COUNT(*) FROM g WHERE 1 = 0 GROUP BY dept
            QUALIFY sal + RANK() OVER (ORDER BY COUNT(*)) > 1""");
        assertEngineAnswer("REFUSED SQL compilation error: | [G.DEPT] is not a valid group by expression",
            "SELECT COUNT(*) FROM g GROUP BY UPPER(dept) QUALIFY dept || RANK() OVER (ORDER BY COUNT(*)) = 'A3'");
        assertEngineAnswer("REFUSED SQL compilation error: error line 1 at position 45 | invalid identifier 'NOSUCH'",
            "SELECT COUNT(*) FROM g GROUP BY dept QUALIFY nosuch || RANK() OVER (ORDER BY dept) > 1");
    }

    /** A select item's name reads the item in a QUALIFY, also where a column that is no key has the name. */
    @Test
    public void aQualifyReadsASelectItemByItsName() {
        assertEngineAnswer("1 ;; 1 ;; 2",
            "SELECT COUNT(*) sal FROM g GROUP BY dept QUALIFY sal + RANK() OVER (ORDER BY dept) >= 3 ORDER BY 1");
    }

    /** A window call among the sort keys of a grouped query is refused whatever stands beside it. */
    @Test
    public void aSortKeyOfAGroupedQueryTakesNoWindowCall() {
        final String refused = "REFUSED SQL compilation error: | [RANK() OVER (ORDER BY COUNT(*) ASC NULLS LAST)] is "
            + "not a valid order by expression";
        assertEngineAnswer(refused,
            "SELECT dept, COUNT(*) FROM g GROUP BY dept ORDER BY dept || RANK() OVER (ORDER BY COUNT(*))");
        assertEngineAnswer(refused,
            "SELECT COUNT(*) FROM g GROUP BY dept ORDER BY dept || RANK() OVER (ORDER BY COUNT(*))");
    }
}
