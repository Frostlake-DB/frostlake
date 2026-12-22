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
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A stream's net changes keep rows apart that hold the same values: each change belongs to the row whose
 * METADATA$ROW_ID it carries, whatever another row held meanwhile.
 */
public class StreamEqualRowsTest extends BaseDatabaseTest {

    private List<String> changes(final String stream) {
        final List<String> rows = new ArrayList<>();
        for (final Row row : engine.executeQuery("SELECT id, METADATA$ACTION, METADATA$ISUPDATE, DENSE_RANK() OVER "
                + "(ORDER BY METADATA$ROW_ID) FROM " + stream + " ORDER BY 1, 2, 3, 4").getRows()) {
            rows.add(String.valueOf(row.getValues().subList(0, 3)));
        }
        return rows;
    }

    private String distinctIds(final String stream) {
        return String.valueOf(engine.executeQuery("SELECT COUNT(DISTINCT METADATA$ROW_ID) FROM " + stream).getRows()
            .get(0).getValue(0));
    }

    private void sources() {
        engine.execute("CREATE TABLE t (id INT)");
        engine.execute("INSERT INTO t VALUES (1)");
        engine.execute("CREATE VIEW v AS SELECT id FROM t");
        engine.execute("CREATE STREAM st ON TABLE t");
        engine.execute("CREATE STREAM sv ON VIEW v");
    }

    @Test
    public void anUpdateOfTwoEqualRowsIsTwoRowsChanges() {
        sources();
        engine.execute("INSERT INTO t VALUES (0)");
        engine.execute("UPDATE t SET id = 1 WHERE id = 0");
        engine.execute("UPDATE t SET id = 3 WHERE id = 1");
        for (final String stream : new String[] {"st", "sv"}) {
            assertEquals(Arrays.asList("[1, DELETE, true]", "[3, INSERT, false]", "[3, INSERT, true]"),
                changes(stream), stream);
            assertEquals("2", distinctIds(stream), stream);
        }
    }

    /** Both rows hold 1 as they are deleted: the one there at the offset left, the new one came and went. */
    @Test
    public void aDeleteOfTwoEqualRowsLeavesTheChangeOfTheOneThatWasThere() {
        sources();
        engine.execute("INSERT INTO t VALUES (0)");
        engine.execute("UPDATE t SET id = 1 WHERE id = 0");
        engine.execute("DELETE FROM t WHERE id = 1");
        for (final String stream : new String[] {"st", "sv"}) {
            assertEquals(Arrays.asList("[1, DELETE, false]"), changes(stream), stream);
        }
    }
}
