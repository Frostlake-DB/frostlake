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
import dev.frostlake.storage.ResultSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Time Travel (AT / BEFORE) does not apply to a stream (Snowflake) — a stream source with an AT/BEFORE
 * clause is rejected rather than silently read at its current offset as if the clause were absent, as a
 * compilation error (1857 / 01000) naming the stream by its alias where it has one and the place the reference
 * starts. Plain stream reads and table Time Travel are unaffected.
 */
public class StreamTimeTravelUnsupportedTest extends BaseDatabaseTest {

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE base (id INTEGER)");
        engine.execute("INSERT INTO base VALUES (1), (2)");
        engine.execute("CREATE STREAM strm ON TABLE base");
        engine.execute("INSERT INTO base VALUES (3)"); // one unconsumed change (row 3)
    }

    @Test
    public void plainStreamReadStillWorks() {
        final ResultSet rs = engine.executeQuery("SELECT COUNT(*) AS c FROM strm");
        assertEquals(1L, ((Number) rs.getRows().get(0).getValue(0)).longValue());
    }

    @Test
    public void atClauseOnStreamIsRejected() {
        assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery("SELECT * FROM strm AT(OFFSET => -60)");
            }
        });
    }

    @Test
    public void beforeClauseOnStreamIsRejected() {
        assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery("SELECT * FROM strm BEFORE(STATEMENT => 'x')");
            }
        });
    }

    private String refusal(final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery(sql);
            }
        }).getMessage();
    }

    private static String refused(final String name, final int line, final int position) {
        return "SQL compilation error: Cannot select from stream " + name
            + ": Selecting from streams with time travel is not supported in line " + line + " position " + position;
    }

    @Test
    public void theRefusalNamesTheStreamOrItsAliasAndWhereItStands() {
        assertEquals(refused("STRM", 1, 14), refusal("SELECT * FROM strm AT(OFFSET => -1)"));
        assertEquals(refused("STRM", 1, 14), refusal("SELECT * FROM test_schema.strm AT(OFFSET => -1)"));
        assertEquals(refused("Ab c", 1, 14), refusal("SELECT * FROM strm AT(OFFSET => -1) AS \"Ab c\""));
        assertEquals(refused("M", 1, 24),
            refusal("SELECT * FROM base JOIN strm BEFORE(OFFSET => -1) m ON base.id = m.id"));
        assertEquals(refused("STRM", 3, 4), refusal("SELECT *\n  FROM\n    strm AT(OFFSET => -1)"));
        assertEquals(refused("STRM", 1, 29), refusal("SELECT * FROM (SELECT * FROM strm AT(OFFSET => -1))"));
        assertEquals(refused("STRM", 1, 14), refusal("SELECT * FROM strm CHANGES(INFORMATION => DEFAULT) AT(OFFSET => -1)"));
        assertEquals(refused("STRM", 1, 25), refusal("SELECT * FROM IDENTIFIER('strm') AT(OFFSET => -1)"));
        assertEquals(refused("STRM", 1, 17), refusal("SELECT nope FROM strm AT(OFFSET => -1)"));
        assertEquals(refused("STRM", 1, 32), refusal("CREATE VIEW vv AS SELECT * FROM strm AT(OFFSET => -1)"));
    }

    @Test
    public void aMergeSourceIsRefusedAlike() {
        engine.execute("CREATE TABLE tgt (id INTEGER)");
        assertEquals(refused("STRM", 1, 21), refusal(
            "MERGE INTO tgt USING strm AT(OFFSET => -1) ON tgt.id = strm.id WHEN NOT MATCHED THEN INSERT (id) VALUES (strm.id)"));
        assertEquals(refused("S", 1, 21), refusal(
            "MERGE INTO tgt USING strm AT(OFFSET => -1) AS s ON tgt.id = s.id WHEN NOT MATCHED THEN INSERT (id) VALUES (s.id)"));
    }

    @Test
    public void theRefusalCarriesItsCode() {
        assertEquals("1857|01000", engine.executeQuery("""
            EXECUTE IMMEDIATE $$
            BEGIN
              SELECT * FROM strm AT(OFFSET => -1);
              RETURN 'read';
            EXCEPTION WHEN OTHER THEN
              RETURN SQLCODE || '|' || SQLSTATE;
            END;
            $$""").getRows().get(0).getValue(0));
    }

    @Test
    public void timeTravelOnRegularTableIsUnaffected() {
        // OFFSET => 0 (now): a negative offset would race the table's own creation instant, which
        // time travel refuses on any transport once the offset reaches back past it.
        assertDoesNotThrow(new Executable() {
            @Override
            public void execute() {
                engine.executeQuery("SELECT * FROM base AT(OFFSET => 0)");
            }
        });
    }
}
