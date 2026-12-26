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

import org.junit.jupiter.api.Test;

/**
 * An aggregation policy's ENTITY KEY goes on counting entities through a derived table that does not hand the key's
 * column out, a join inside the derived table included: a group of three rows of one entity stays below a floor of
 * three and folds into the remainder. Without an entity key, the rows a join repeats do not lift a group over the
 * floor.
 */
public class AggregationPolicyEntityKeyDroppedTest extends AggregationPolicyCases {

    @Override
    protected void setupTest() {
        super.setupTest();
        // Department a holds three rows of one entity, b two rows of two entities, c three rows of three.
        engine.execute("CREATE TABLE e (uid INT, dept VARCHAR, sal INT)");
        engine.execute("INSERT INTO e VALUES (1,'a',1),(1,'a',2),(1,'a',3),(2,'b',4),(3,'b',5),"
            + "(4,'c',6),(5,'c',7),(6,'c',8)");
        engine.execute("ALTER TABLE e SET AGGREGATION POLICY ap_3 ENTITY KEY (uid)");
        engine.execute("CREATE TABLE dup AS SELECT 1 n UNION ALL SELECT 2");
        engine.execute("CREATE TABLE e2 (dept VARCHAR, sal INT) WITH AGGREGATION POLICY ap_3");
        engine.execute("INSERT INTO e2 VALUES ('a',1),('a',2),('a',3),('b',4),('b',5)");
    }

    @Test
    public void theTableItselfCountsEntities() {
        assertRows("[c,3] [null,5]", "SELECT dept, COUNT(*) FROM e GROUP BY dept ORDER BY 1");
    }

    @Test
    public void aDerivedTableWithoutTheKeyColumnStillCountsEntities() {
        assertRows("[c,3] [null,5]", "SELECT dept, COUNT(*) FROM (SELECT dept FROM e) GROUP BY dept ORDER BY 1");
    }

    @Test
    public void aJoinInsideTheDerivedTableStillCountsEntities() {
        assertRows("[c,6] [null,10]",
            "SELECT dept, COUNT(*) FROM (SELECT e.dept FROM e JOIN dup ON TRUE) GROUP BY dept ORDER BY 1");
        assertRows("[c,6] [null,10]", "SELECT e.dept, COUNT(*) FROM e JOIN dup ON TRUE GROUP BY e.dept ORDER BY 1");
    }

    @Test
    public void aCommonTableExpressionAndANestedDerivedTableCountEntitiesToo() {
        assertRows("[c,3] [null,5]",
            "WITH c AS (SELECT dept FROM e) SELECT dept, COUNT(*) FROM c GROUP BY dept ORDER BY 1");
        assertRows("[c,3] [null,5]",
            "SELECT dept, COUNT(*) FROM (SELECT dept FROM (SELECT uid, dept FROM e)) GROUP BY dept ORDER BY 1");
        assertRows("[c,3] [null,5]",
            "SELECT dept, COUNT(*) FROM (SELECT dept FROM (SELECT dept, sal FROM e)) GROUP BY dept ORDER BY 1");
    }

    @Test
    public void withoutAnEntityKeyRepeatedRowsDoNotReachTheFloor() {
        assertRows("[a,6] [null,null]",
            "SELECT dept, COUNT(*) FROM (SELECT e2.dept FROM e2 JOIN dup ON TRUE) GROUP BY dept ORDER BY 1");
    }
}
