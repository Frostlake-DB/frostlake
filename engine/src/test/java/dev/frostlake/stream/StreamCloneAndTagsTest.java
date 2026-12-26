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

package dev.frostlake.stream;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** CREATE STREAM … CLONE, CREATE STREAM … COPY GRANTS and ALTER STREAM … SET | UNSET TAG. */
public class StreamCloneAndTagsTest extends BaseDatabaseTest {

    private long count(final String stream) {
        return ((Number) engine.executeQuery("SELECT COUNT(*) FROM " + stream).getRows().get(0).getValue(0))
            .longValue();
    }

    @Test
    public void aCloneInheritsTheSourcesOffset() {
        engine.execute("CREATE TABLE src_t (a INT)");
        // No COPY GRANTS here: a plain create has no source to copy from, and the account refuses it.
        engine.execute("CREATE STREAM src_s ON TABLE src_t APPEND_ONLY = TRUE COMMENT = 'orig'");
        engine.execute("INSERT INTO src_t VALUES (1), (2)");
        engine.execute("CREATE STREAM clone_s CLONE src_s");
        assertEquals(2L, count("clone_s"), "the clone holds the source's pending changes");
        engine.execute("CREATE TABLE sink (a INT)");
        engine.execute("INSERT INTO sink SELECT a FROM src_s");
        assertEquals(0L, count("src_s"));
        assertEquals(2L, count("clone_s"), "consuming the source leaves the clone's offset alone");
        engine.execute("INSERT INTO src_t VALUES (3)");
        assertEquals(3L, count("clone_s"), "the clone records later changes too");
        final ResultSet shown = engine.executeQuery("SHOW STREAMS LIKE 'CLONE_S'");
        assertEquals("APPEND_ONLY", shown.getRows().get(0).getValue(shown.getColumnIndex("mode")));
        assertEquals("orig", shown.getRows().get(0).getValue(shown.getColumnIndex("comment")));
    }

    @Test
    public void cloneModesAndRefusals() {
        engine.execute("CREATE TABLE modes_t (a INT)");
        engine.execute("CREATE STREAM modes_s ON TABLE modes_t");
        engine.execute("CREATE STREAM modes_c CLONE modes_s COPY GRANTS");
        final RuntimeException exists = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute("CREATE STREAM modes_c CLONE modes_s");
            }
        });
        assertTrue(exists.getMessage().contains("already exists"), exists.getMessage());
        engine.execute("CREATE STREAM IF NOT EXISTS modes_c CLONE modes_s");
        engine.execute("CREATE OR REPLACE STREAM modes_c CLONE modes_s");
        final RuntimeException missing = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute("CREATE STREAM other_c CLONE no_such_stream");
            }
        });
        assertTrue(missing.getMessage().contains("does not exist"), missing.getMessage());
    }

    @Test
    public void aStreamCarriesTags() {
        engine.execute("CREATE TAG owner_tag");
        engine.execute("CREATE TABLE tag_t (a INT)");
        engine.execute("CREATE STREAM tag_s ON TABLE tag_t");
        engine.execute("ALTER STREAM tag_s SET TAG owner_tag = 'team'");
        assertEquals("team", engine.executeQuery("SELECT SYSTEM$GET_TAG('owner_tag', 'tag_s', 'STREAM')")
            .getRows().get(0).getValue(0));
        engine.execute("ALTER STREAM tag_s UNSET TAG owner_tag");
        assertEquals(0, engine.executeQuery("SELECT * FROM TABLE(INFORMATION_SCHEMA.TAG_REFERENCES("
            + "'tag_s', 'STREAM'))").getRowCount());
    }

    private String rows(final String sql) {
        final StringBuilder out = new StringBuilder();
        for (final Row row : engine.executeQuery(sql).getRows()) {
            out.append(out.length() == 0 ? "" : " ;; ").append(row.getValues());
        }
        return out.toString();
    }

    @Test
    public void aCloneOfAnUnreadStreamKeepsItsInitialRows() {
        engine.execute("CREATE TABLE init_t (a INT)");
        engine.execute("INSERT INTO init_t VALUES (1), (2)");
        engine.execute("CREATE STREAM init_s ON TABLE init_t SHOW_INITIAL_ROWS = TRUE");
        engine.execute("CREATE STREAM init_c CLONE init_s");
        final String read = "SELECT a, METADATA$ACTION FROM init_c ORDER BY 1";
        assertEquals("[1, INSERT] ;; [2, INSERT]", rows(read), "the rows that were there, as the source lists them");
        engine.execute("INSERT INTO init_t VALUES (3)");
        engine.execute("CREATE TABLE init_sink (a INT)");
        engine.execute("INSERT INTO init_sink SELECT a FROM init_s");
        assertEquals("[1, INSERT] ;; [2, INSERT]", rows(read), "consuming the source leaves the clone's rows");
        engine.execute("INSERT INTO init_sink SELECT a FROM init_c");
        assertEquals("[3, INSERT]", rows(read), "once they are consumed the clone lists the changes since");
        assertEquals("[1] ;; [1] ;; [2] ;; [2]", rows("SELECT a FROM init_sink ORDER BY 1"));
    }

    @Test
    public void aCloneGoesStaleWhenItsSourceWould() {
        engine.execute("CREATE TABLE stale_t (a INT)");
        engine.execute("CREATE STREAM stale_s ON TABLE stale_t");
        engine.execute("INSERT INTO stale_t VALUES (1)");
        engine.execute("CREATE TABLE stale_sink (a INT)");
        engine.execute("INSERT INTO stale_sink SELECT a FROM stale_s");
        // The consumption is put at an instant of its own, which no later statement's clock repeats.
        engine.getCatalog().getDatabase("TEST_DB").getSchema("TEST_SCHEMA").getStream("STALE_S")
            .restoreLastConsumedAt(LocalDateTime.of(2030, 1, 1, 0, 0, 0));
        engine.execute("CREATE STREAM stale_c CLONE stale_s");
        final String after = "SHOW STREAMS LIKE 'STALE_%' ->> SELECT \"name\", \"stale_after\" FROM $1 ORDER BY 1";
        final List<Row> shown = engine.executeQuery(after).getRows();
        assertEquals(2, shown.size());
        assertEquals("STALE_C", shown.get(0).getValue(0));
        assertEquals(String.valueOf(shown.get(1).getValue(1)), String.valueOf(shown.get(0).getValue(1)),
            "the clone counts from its source's last consumption");
        assertTrue(String.valueOf(shown.get(0).getValue(1)).startsWith("2030-01-1"),
            String.valueOf(shown.get(0).getValue(1)));
    }
}
