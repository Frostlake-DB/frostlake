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
package dev.frostlake.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/**
 * A masking policy whose body fails on a row: a query that reads the masked column of that row is refused with the
 * body's own failure, never answered NULL or the stored value, and a query that reads other columns or other rows
 * is answered.
 */
public class MaskingPolicyBodyFaultTest extends BaseDatabaseTest {

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE mf (id INT, s VARCHAR)");
        engine.execute("INSERT INTO mf VALUES (1, '12'), (2, 'abc')");
        engine.execute("CREATE MASKING POLICY mf_num AS (v VARCHAR) RETURNS VARCHAR -> TO_NUMBER(v)::VARCHAR");
        engine.execute("ALTER TABLE mf MODIFY COLUMN s SET MASKING POLICY mf_num");
    }

    private String rows(final String sql) {
        final StringBuilder out = new StringBuilder();
        for (final Row row : engine.executeQuery(sql).getRows()) {
            out.append(out.length() > 0 ? "; " : "").append(row.getValues());
        }
        return out.toString();
    }

    private String refusal(final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery(sql);
            }
        }, sql).getMessage();
    }

    @Test
    public void readingTheMaskedColumnOfARowTheBodyFailsOnIsRefused() {
        final String failure = "Numeric value 'abc' is not recognized";
        assertEquals(failure, refusal("SELECT s FROM mf ORDER BY id"));
        assertEquals(failure, refusal("SELECT id, s FROM mf WHERE id = 2"));
        assertEquals(failure, refusal("SELECT COUNT(s) FROM mf"));
        assertEquals(failure, refusal("SELECT id FROM mf WHERE s IS NULL"));
    }

    @Test
    public void whatDoesNotReadThatCellIsAnswered() {
        assertEquals("[12]", rows("SELECT s FROM mf WHERE id = 1"));
        assertEquals("[1]; [2]", rows("SELECT id FROM mf ORDER BY id"));
        assertEquals("[2]", rows("SELECT COUNT(*) FROM mf"));
    }
}
