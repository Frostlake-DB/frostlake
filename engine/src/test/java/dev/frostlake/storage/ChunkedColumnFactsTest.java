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
package dev.frostlake.storage;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.values.ValueRange;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a plan asks of a table's every row is put together from what each chunk of the rows tells of it: a table
 * written since the fact was last asked has the chunks written read, not every row, and the fact is the one a
 * reading of every row answers - to the very value that stands for a bound where several rows hold numbers of one
 * value. The table here holds 10,240 rows in ten chunks.
 */
public class ChunkedColumnFactsTest {

    private static final int ROWS = 10_240;
    /** Types a column by what the plan knows of its range, its days, and a structured column's numbers. */
    private static final String TYPES = "SELECT DISTINCT SYSTEM$TYPEOF(n + 1), SYSTEM$TYPEOF(DAYOFYEAR(day)),"
        + " SYSTEM$TYPEOF(shape:m + 1) FROM seen";

    private DatabaseEngine engine;

    private void open(final boolean chunked) {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_STORAGE_CLUSTERING, String.valueOf(chunked));
        engine = new DatabaseEngine(config);
        engine.execute("CREATE DATABASE d");
        engine.execute("USE d.PUBLIC");
        engine.execute("CREATE TABLE seen (id INT, n NUMBER(18,0), day DATE, shape OBJECT(m NUMBER(38,0)))");
        engine.execute("INSERT INTO seen SELECT SEQ4(), SEQ4() % 100, DATEADD(day, SEQ4() % 50, '2026-01-01'::DATE),"
            + " OBJECT_CONSTRUCT('m', SEQ4() % 90)::OBJECT(m NUMBER(38,0)) FROM TABLE(GENERATOR(ROWCOUNT => " + ROWS + "))");
    }

    @AfterEach
    public void shutTheEngineDown() {
        if (engine != null) {
            engine.shutdown();
        }
    }

    /** A query's first row with the rows read for the facts its plan asked, and the facts drawn. */
    private String asked(final String sql) {
        final long rows = TableStorage.factRowsRead();
        final long facts = TableStorage.factsDrawn();
        final Row row = engine.executeQuery(sql).getRows().get(0);
        return row.getValues() + " rows=" + (TableStorage.factRowsRead() - rows) + " facts="
            + (TableStorage.factsDrawn() - facts);
    }

    @Test
    public void aTableWrittenSinceHasTheChunksWrittenReadForItsFacts() {
        open(true);
        final String narrow = "[NUMBER(19,0)[SB1], NUMBER(4,0)[SB1], NUMBER(38,0)[SB1]]";
        final String wide = "[NUMBER(19,0)[SB8], NUMBER(4,0)[SB2], NUMBER(38,0)[SB8]]";
        // Four facts: a column's range, a date column's days and a structured column's numbers are told chunk by
        // chunk; the fourth stops at the first row that decides it and is asked of the whole list.
        assertEquals(narrow + " rows=" + 4 * ROWS + " facts=4", asked(TYPES));
        assertEquals(narrow + " rows=0 facts=0", asked(TYPES));
        // Ten rows come, in an eleventh chunk: its rows are read for each of the three, and no other chunk's.
        engine.execute("INSERT INTO seen SELECT 20000 + SEQ4(), 7, '2026-01-05'::DATE,"
            + " OBJECT_CONSTRUCT('m', 3)::OBJECT(m NUMBER(38,0)) FROM TABLE(GENERATOR(ROWCOUNT => 10))");
        assertEquals(narrow + " rows=" + (3 * 10 + ROWS + 10) + " facts=4", asked(TYPES));
        // A row that widens every fact: the answers follow, from that chunk's rows alone.
        engine.execute("INSERT INTO seen SELECT 30000, 123456789012, '2026-06-30'::DATE,"
            + " OBJECT_CONSTRUCT('m', 123456789012)::OBJECT(m NUMBER(38,0))");
        assertEquals(wide + " rows=" + (3 * 11 + ROWS + 11) + " facts=4", asked(TYPES));
        // A row rewritten in the fifth chunk: that chunk and the last, which is not full, are new chunks.
        engine.execute("UPDATE seen SET n = 5 WHERE id = 4100");
        assertEquals(wide + " rows=" + (3 * (1024 + 11) + ROWS + 11) + " facts=4", asked(TYPES));
        // The wide row goes: the facts narrow again.
        engine.execute("DELETE FROM seen WHERE id = 30000");
        assertEquals(narrow + " rows=" + (3 * 10 + ROWS + 10) + " facts=4", asked(TYPES));
    }

    @Test
    public void switchedOffEveryRowIsReadAfterEachWrite() {
        open(false);
        final String narrow = "[NUMBER(19,0)[SB1], NUMBER(4,0)[SB1], NUMBER(38,0)[SB1]]";
        assertEquals(narrow + " rows=" + 4 * ROWS + " facts=4", asked(TYPES));
        engine.execute("INSERT INTO seen SELECT 20000, 7, '2026-01-05'::DATE,"
            + " OBJECT_CONSTRUCT('m', 3)::OBJECT(m NUMBER(38,0))");
        assertEquals(narrow + " rows=" + 4 * (ROWS + 1) + " facts=4", asked(TYPES));
    }

    @Test
    public void theRangeToldChunkByChunkIsTheRangeOfEveryRowToTheValueThatStandsForEachBound() {
        final Random random = new Random(5);
        final Object[] values = {Long.valueOf(3), new BigDecimal("3.0"), new BigDecimal("3.00"), Long.valueOf(-7),
            new BigDecimal("-7.0"), Integer.valueOf(9), new BigDecimal("9.000"), "text", null, Double.valueOf(2.5),
            new BigDecimal("0.5"), Long.valueOf(9)};
        for (int round = 0; round < 400; round++) {
            final List<Row> rows = new ArrayList<Row>();
            final int size = random.nextInt(40);
            for (int i = 0; i < size; i++) {
                rows.add(new Row(Long.valueOf(i), values[random.nextInt(round % 3 == 0 ? 3 : values.length)]));
            }
            final ColumnRangeFact fact = new ColumnRangeFact(1);
            final List<ColumnRangePart> parts = new ArrayList<ColumnRangePart>();
            int from = 0;
            while (from < size) {
                final int to = Math.min(size, from + 1 + random.nextInt(7));
                parts.add(fact.part(rows.subList(from, to)));
                from = to;
            }
            final ValueRange whole = TableStorage.rangeOf(rows, 1);
            final ValueRange told = fact.whole(parts);
            assertEquals(whole.isEmpty(), told.isEmpty(), "round " + round);
            assertEquals(whole.isNullable(), told.isNullable(), "round " + round);
            if (!whole.isEmpty()) {
                assertEquals(whole.getMin(), told.getMin(), "the least value, round " + round);
                assertEquals(whole.getMax(), told.getMax(), "the greatest value, round " + round);
            }
            final ValueRange read = fact.read(rows);
            assertEquals(whole.isEmpty(), read.isEmpty());
            if (!whole.isEmpty()) {
                assertEquals(whole.getMin(), read.getMin());
                assertEquals(whole.getMax(), read.getMax());
            }
        }
    }
}
