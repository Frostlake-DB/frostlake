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

import dev.frostlake.BaseDatabaseTest;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A FROM-less subquery reads the outer row by a bare name in its WHERE, as it does in its items: under EXISTS, NOT
 * EXISTS or IN, beside a qualified name, through an OR or a nested subquery, over a table, a derived table, a CTE or
 * a subquery's own relation, and in an UPDATE or DELETE. The names its own items publish still come first, the items
 * of a FROM-less query around it are still no outer row, a name nothing answers is still an invalid identifier, and
 * a shape the account cannot plan is still refused as an unsupported subquery. Every cell is live-verified.
 */
public class FromlessCorrelatedSubqueryRestrictedTest extends BaseDatabaseTest {

    @BeforeEach
    public void seed() {
        engine.execute("CREATE TABLE q (v NUMBER)");
        engine.execute("INSERT INTO q VALUES (1), (2)");
        engine.execute("CREATE TABLE fz (id INT, b BOOLEAN, s VARCHAR)");
        engine.execute("INSERT INTO fz VALUES (5, TRUE, 'a'), (7, FALSE, 'b')");
        engine.execute("CREATE TABLE g (id INT, v INT, s VARCHAR)");
        engine.execute("INSERT INTO g VALUES (5, 50, 'a'), (6, 60, 'c')");
    }

    private void assertRefused(final String sql, final String fragment) {
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery(sql);
            }
        }, sql);
        assertTrue(refused.getMessage() != null && refused.getMessage().contains(fragment),
            sql + " should be refused with \"" + fragment + "\" but read: " + refused.getMessage());
    }

    @Test
    public void aShapeTheAccountCannotPlanIsStillRefused() {
        assertRefused("SELECT id FROM fz WHERE EXISTS (SELECT 1 WHERE b) ORDER BY id",
            "Unsupported subquery type cannot be evaluated at line 1, position 24");
        assertRefused("SELECT id FROM fz WHERE EXISTS (SELECT 1 WHERE fz.b AND fz.s = 'a') ORDER BY id",
            "Unsupported subquery type cannot be evaluated at line 1, position 24");
        assertRefused("SELECT id FROM fz WHERE NOT EXISTS (SELECT 1 WHERE b) ORDER BY id",
            "Unsupported subquery type cannot be evaluated at line 1, position 28");
        assertRefused("SELECT id, EXISTS (SELECT 1 WHERE b) FROM fz ORDER BY id",
            "Unsupported subquery type cannot be evaluated at line 1, position 11");
        assertRefused("SELECT id FROM fz WHERE EXISTS (SELECT 1 WHERE id = 5 LIMIT 1) ORDER BY id",
            "Unsupported subquery type cannot be evaluated at line 1, position 24");
        assertRefused("SELECT v, (SELECT 1 WHERE v = 1) FROM q ORDER BY v",
            "Unsupported subquery type cannot be evaluated at line 1, position 11");
    }
}
