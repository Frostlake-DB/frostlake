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
package dev.frostlake.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/**
 * Under {@code query.memory.limitMb} a statement whose intermediate results would hold more than the limit is
 * refused - a product while it grows, a projection, a grouping, a set operation, a generator, and a DML reading
 * one - and changes nothing; a statement that only filters, counts or aggregates a table larger than the limit
 * into a small result is answered, the statement after a refused one runs as if nothing had happened, and an
 * engine with no limit answers them all.
 */
public class QueryMemoryLimitTest {

    private DatabaseEngine engine;

    private void start(final int limitMb) {
        final EngineConfig config = new EngineConfig();
        if (limitMb > 0) {
            config.setProperty(EngineConfig.PROP_QUERY_MEMORY_LIMIT_MB, String.valueOf(limitMb));
        }
        engine = new DatabaseEngine(config);
        engine.execute("CREATE DATABASE MEM_DB");
        engine.execute("USE SCHEMA MEM_DB.PUBLIC");
        engine.execute("CREATE TABLE SMALL (ID INT, PAYLOAD VARCHAR)");
        engine.execute("CREATE TABLE WIDE (ID INT, PAYLOAD VARCHAR)");
        engine.execute("CREATE TABLE INTO_T (ID INT, PAYLOAD VARCHAR)");
        // Batches under the limit, which together hold several times it.
        for (int batch = 0; batch < 4; batch++) {
            engine.execute("INSERT INTO SMALL SELECT SEQ8(), 'p' || SEQ8() FROM TABLE(GENERATOR(ROWCOUNT => 1000))");
        }
        for (int batch = 0; batch < 12; batch++) {
            engine.execute("INSERT INTO WIDE SELECT SEQ8() + " + batch * 5000
                + ", RPAD('w', 200, 'x') FROM TABLE(GENERATOR(ROWCOUNT => 5000))");
        }
    }

    @AfterEach
    public void shutDown() {
        engine.shutdown();
    }

    private void assertRefused(final String sql) {
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        }, sql);
        assertTrue(String.valueOf(refused.getMessage()).contains("Query exceeded its memory budget")
            && refused.getMessage().contains("query.memory.limitMb allows a statement 4 MB"),
            sql + ": " + refused.getMessage());
    }

    private long number(final String sql) {
        return ((Number) engine.execute(sql).getResultSets().get(0).getRows().get(0).getValue(0)).longValue();
    }

    @Test
    public void aStatementThatBuildsMoreThanTheLimitIsRefused() {
        start(4);
        assertRefused("SELECT COUNT(*) FROM SMALL A CROSS JOIN SMALL B");
        assertRefused("SELECT COUNT(*) FROM SMALL A JOIN SMALL B ON A.ID <> B.ID");
        assertRefused("SELECT COUNT(*) FROM SMALL A JOIN WIDE B ON A.ID = B.ID % 1000");
        assertRefused("SELECT ID, PAYLOAD || 'x' FROM WIDE");
        assertRefused("SELECT COUNT(*) FROM (SELECT PAYLOAD || ID P FROM WIDE GROUP BY 1)");
        assertRefused("SELECT COUNT(*) FROM (SELECT PAYLOAD || 'a' FROM WIDE UNION ALL SELECT PAYLOAD || 'b' FROM WIDE)");
        assertRefused("SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => 5000000))");
    }

    @Test
    public void aStageThatWouldNeverFitIsRefusedWhileItGrows() {
        start(4);
        // Sixty gigabytes of projected text and four hundred million flattened rows: refused by the budget as
        // they grow, where a stage counted only at its end would have run the heap out first.
        assertRefused("SELECT REPEAT('x', 1000000) FROM WIDE");
        assertRefused("SELECT COUNT(*) FROM SMALL, LATERAL FLATTEN(INPUT => ARRAY_GENERATE_RANGE(0, 100000))");
        assertEquals(4000, number("SELECT COUNT(*) FROM SMALL"));
    }

    @Test
    public void aRefusedWriteChangesNothing() {
        start(4);
        assertRefused("INSERT INTO INTO_T SELECT ID, PAYLOAD || 'x' FROM WIDE");
        assertEquals(0, number("SELECT COUNT(*) FROM INTO_T"));
        assertRefused("CREATE TABLE MADE AS SELECT A.ID, B.PAYLOAD FROM SMALL A CROSS JOIN SMALL B");
        assertEquals(0, number("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME = 'MADE'"));
    }

    @Test
    public void aStatementThatHoldsLittleIsAnsweredOverATableLargerThanTheLimit() {
        start(4);
        assertEquals(60000, number("SELECT COUNT(*) FROM WIDE"));
        assertEquals(60000, number("SELECT COUNT(*) FROM WIDE WHERE PAYLOAD LIKE 'w%'"));
        assertEquals(60000, number("SELECT COUNT(DISTINCT ID) FROM WIDE"));
        assertEquals(59999, number("SELECT MAX(ID) FROM WIDE"));
        assertEquals(10, number("SELECT COUNT(*) FROM (SELECT * FROM WIDE WHERE PAYLOAD LIKE 'w%' LIMIT 10)"));
        // The statement after a refused one starts with a budget of its own.
        assertRefused("SELECT COUNT(*) FROM SMALL A CROSS JOIN SMALL B");
        assertEquals(4000, number("SELECT COUNT(*) FROM SMALL"));
    }

    @Test
    public void withoutALimitTheyAreAllAnswered() {
        start(0);
        assertEquals(16000000, number("SELECT COUNT(*) FROM SMALL A CROSS JOIN SMALL B"));
        assertEquals(60000, number("SELECT COUNT(*) FROM (SELECT ID, PAYLOAD || 'x' FROM WIDE)"));
    }
}
