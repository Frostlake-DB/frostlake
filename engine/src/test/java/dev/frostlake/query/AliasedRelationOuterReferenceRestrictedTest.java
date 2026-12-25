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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.frostlake.BaseDatabaseTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/**
 * An alias hides its relation's own name, so inside {@code (SELECT MAX(f2.id) - fz.id FROM fz f2)} the
 * qualifier FZ reaches no relation of the subquery and reads the row around it. Frostlake took it for the
 * aliased relation's own column and refused the item as ungrouped (live-verified).
 */
public class AliasedRelationOuterReferenceRestrictedTest extends BaseDatabaseTest {

    private static final String UNSUPPORTED =
        "SQL compilation error:\nUnsupported subquery type cannot be evaluated at line 1, position 12";

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE fz (id INT, b BOOLEAN)");
        engine.execute("INSERT INTO fz VALUES (5, TRUE), (7, FALSE)");
        engine.execute("CREATE TABLE g (id INT, v INT)");
        engine.execute("INSERT INTO g VALUES (5, 50), (6, 60)");
    }

    private String refusal(final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery(sql);
            }
        }).getMessage();
    }

    @Test
    public void whatStaysRefusedKeepsItsOwnSentence() {
        // The aliased relation's own column, ungrouped, is still the grouped sentence.
        assertEquals("SQL compilation error:\n[F2.ID] is not a valid group by expression",
            refusal("SELECT id, (SELECT MAX(f2.id) - f2.id FROM fz f2) FROM fz ORDER BY id"));
        // An outer name beside the aggregates is answered only in the shapes live can plan.
        assertEquals(UNSUPPORTED, refusal("SELECT id, (SELECT MAX(fz.id) FROM fz f2) FROM fz ORDER BY id"));
        assertEquals(UNSUPPORTED, refusal("SELECT id, (SELECT fz.id FROM fz f2 LIMIT 1) FROM fz ORDER BY id"));
        assertEquals(UNSUPPORTED,
            refusal("SELECT id, (SELECT MAX(f2.id) - fz.id FROM fz AS f2 WHERE f2.b) FROM fz ORDER BY id"));
        assertEquals(UNSUPPORTED, refusal("SELECT id, (SELECT SUM(f2.id) + fz.id FROM fz f2) FROM fz ORDER BY id"));
    }
}
