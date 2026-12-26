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

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.storage.ResultSet;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code query.memory.limitMb} against what a statement builds beside the rows of its stages - what an aggregate
 * collects, the parts of a text, a block's variables, the new rows of a write - and against what only looks large: a
 * value many rows share, values made one after another and dropped.
 */
public class QueryMemoryHeldValuesTest {

    private DatabaseEngine engine;

    @BeforeEach
    public void start() {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_QUERY_MEMORY_LIMIT_MB, "4");
        engine = new DatabaseEngine(config);
        engine.execute("CREATE DATABASE MEM_DB");
        engine.execute("USE SCHEMA MEM_DB.PUBLIC");
        engine.execute("CREATE TABLE T (N INT, G INT, S VARCHAR)");
        engine.execute("INSERT INTO T SELECT SEQ8(), MOD(SEQ8(), 4), 'p' || SEQ8() FROM TABLE(GENERATOR(ROWCOUNT => 4000))");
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
        assertTrue(String.valueOf(refused.getMessage()).contains("Query exceeded its memory budget: its intermediate"
            + " results hold about ") && refused.getMessage().endsWith(" MB, and query.memory.limitMb allows a statement"
            + " 4 MB."), sql + ": " + refused.getMessage());
        // The next statement has a budget of its own.
        assertEquals(4000L, number("SELECT COUNT(*) FROM T"), sql);
    }

    private long number(final String sql) {
        final List<ResultSet> results = engine.execute(sql).getResultSets();
        return ((Number) results.get(results.size() - 1).getRows().get(0).getValue(0)).longValue();
    }

    @Test
    public void whatAnAggregateCollectsCounts() {
        assertRefused("SELECT ARRAY_SIZE(ARRAY_AGG(REPEAT(S, 1000))) FROM T");
        assertRefused("SELECT COUNT(DISTINCT REPEAT(S, 1000)) FROM T");
        assertRefused("SELECT LENGTH(LISTAGG(REPEAT(S, 1000), ',')) FROM T");
        assertRefused("SELECT COUNT(*) FROM (SELECT REPEAT(S, 1000) K FROM T GROUP BY K)");
        assertRefused("SELECT MAX(ARRAY_SIZE(A)) FROM (SELECT ARRAY_AGG(REPEAT(S, 1000)) OVER (PARTITION BY G) A FROM T)");
    }

    @Test
    public void theKeysAndArmsOfSetOperationsCount() {
        assertRefused("SELECT COUNT(*) FROM (SELECT DISTINCT REPEAT(S, 1000) FROM T)");
        assertRefused("SELECT COUNT(*) FROM (SELECT REPEAT(S, 300) FROM T INTERSECT SELECT REPEAT(S, 300) FROM T)");
        assertRefused("SELECT COUNT(*) FROM T WHERE REPEAT(S, 1000) IN (SELECT REPEAT(S, 1000) FROM T)");
    }

    @Test
    public void whatATableFunctionAnswersCounts() {
        assertRefused("SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => 1000000))");
        assertRefused("SELECT COUNT(*) FROM TABLE(FLATTEN(INPUT => ARRAY_GENERATE_RANGE(0, 1000000)))");
        assertRefused("SELECT COUNT(*) FROM TABLE(SPLIT_TO_TABLE(REPEAT('a,', 200000), ','))");
        assertRefused("SELECT COUNT(*) FROM TABLE(STRTOK_SPLIT_TO_TABLE(REPEAT('a,', 200000), ','))");
    }

    @Test
    public void whatAFunctionMakesOfOneTextCounts() {
        assertRefused("SELECT ARRAY_SIZE(SPLIT(REPEAT('a,', 200000), ','))");
        assertRefused("SELECT ARRAY_SIZE(STRTOK_TO_ARRAY(REPEAT('a,', 200000), ','))");
        assertRefused("SELECT ARRAY_SIZE(REGEXP_SUBSTR_ALL(REPEAT('a,', 200000), 'a'))");
        assertRefused("SELECT ARRAY_SIZE(PARSE_JSON('[' || REPEAT('1,', 200000) || '1]'))");
        assertRefused("SELECT ARRAY_SIZE(TRANSFORM(ARRAY_GENERATE_RANGE(0, 1000), X -> REPEAT('q', 10000)))");
        assertRefused("SELECT LENGTH(REPEAT('x', 3000000) || REPEAT('y', 3000000))");
    }

    @Test
    public void theLargeValuesOfOneRowCountAsTheyAreMade() {
        assertRefused("SELECT REPEAT('a', 1000000), REPEAT('b', 1000000), REPEAT('c', 1000000), REPEAT('d', 1000000),"
            + " REPEAT('e', 1000000)");
        assertRefused("SELECT REPEAT('a', 1000000), REPEAT('b', 1000000), REPEAT('c', 1000000), REPEAT('d', 1000000),"
            + " REPEAT('e', 1000000) FROM T LIMIT 1");
    }

    @Test
    public void aRecursionAndAPatternCount() {
        assertRefused("WITH RECURSIVE R AS (SELECT 1 AS I, REPEAT('x', 10000) AS V UNION ALL"
            + " SELECT I + 1, V || 'y' FROM R WHERE I < 5000) SELECT COUNT(*) FROM R");
        assertRefused("""
            SELECT COUNT(*) FROM T MATCH_RECOGNIZE (PARTITION BY G ORDER BY N
                MEASURES REPEAT(LAST(S), 1000) AS A ALL ROWS PER MATCH PATTERN (X+) DEFINE X AS N >= 0)
            """);
    }

    @Test
    public void theNewRowsOfAWriteCountAndARefusedWriteChangesNothing() {
        assertRefused("UPDATE T SET S = REPEAT(S, 1000)");
        assertRefused("UPDATE T SET S = REPEAT(Q.S, 1000) FROM (SELECT N, S FROM T) Q WHERE T.N = Q.N");
        assertRefused("MERGE INTO T USING (SELECT N, S FROM T) Q ON T.N = Q.N"
            + " WHEN MATCHED THEN UPDATE SET S = REPEAT(Q.S, 1000)");
        assertRefused("MERGE INTO T USING (SELECT N + 4000 N, S FROM T) Q ON T.N = Q.N"
            + " WHEN NOT MATCHED THEN INSERT (N, S) VALUES (Q.N, REPEAT(Q.S, 1000))");
        assertRefused("INSERT INTO T SELECT N, G, REPEAT(S, 1000) FROM T");
        assertEquals(5L, number("SELECT MAX(LENGTH(S)) FROM T"));
    }

    @Test
    public void theVariablesOfABlockCount() {
        assertRefused("""
            EXECUTE IMMEDIATE $$
            DECLARE
                A ARRAY DEFAULT ARRAY_CONSTRUCT();
            BEGIN
                FOR I IN 1 TO 200 DO
                    A := ARRAY_APPEND(A, REPEAT('x', 50000));
                END FOR;
                RETURN ARRAY_SIZE(A);
            END $$
            """);
        assertRefused("""
            EXECUTE IMMEDIATE $$
            DECLARE
                A RESULTSET;
                B RESULTSET;
                C RESULTSET;
            BEGIN
                A := (SELECT REPEAT(S, 100) V FROM T);
                B := (SELECT REPEAT(S, 101) V FROM T);
                C := (SELECT REPEAT(S, 102) V FROM T);
                RETURN 1;
            END $$
            """);
    }

    @Test
    public void aHandlerTakesTheRefusalAndRunsWithWhatIsLeft() {
        assertEquals(4000L, number("""
            EXECUTE IMMEDIATE $$
            DECLARE
                C INT DEFAULT 0;
            BEGIN
                SELECT COUNT(*) FROM T A, T B;
                RETURN -1;
            EXCEPTION
                WHEN OTHER THEN
                    SELECT COUNT(*) INTO :C FROM (SELECT S || 'x' FROM T);
                    RETURN C;
            END $$
            """));
    }

    @Test
    public void aValueSharedByRowsCountsOnce() {
        // A text of a thousand rows for each of them: megabytes counted by the row, some kilobytes held.
        assertEquals(4000L, number("SELECT COUNT(B) FROM (SELECT N, LISTAGG(S, ',') WITHIN GROUP (ORDER BY N)"
            + " OVER (PARTITION BY G) B FROM T)"));
        assertEquals(4000L, number("SELECT COUNT(V) FROM (SELECT X.N, D.V FROM T X JOIN"
            + " (SELECT G, REPEAT(MAX(S), 20000) V FROM T GROUP BY G) D ON X.G = D.G)"));
        // An array whose elements are made as they are read holds none of them.
        assertEquals(1000000001L, number("SELECT ARRAY_SIZE(ARRAY_INSERT([1, 2], 1000000000, 9))"));
        assertEquals(30000000L, number("SELECT ARRAY_SIZE(ARRAY_GENERATE_RANGE(0, 30000000))"));
        engine.execute("CREATE TABLE D (N INT, O OBJECT)");
        for (int batch = 0; batch < 4; batch++) {
            engine.execute("INSERT INTO D SELECT N, OBJECT_CONSTRUCT('k', REPEAT(S, 400)) FROM T WHERE G = " + batch);
        }
        assertEquals(4000L, number("SELECT COUNT(K) FROM (SELECT O:k K FROM D)"));
        assertEquals(4000L, number("SELECT COUNT(K) FROM (SELECT O:k::VARCHAR K FROM D ORDER BY N)"));
    }

    @Test
    public void valuesLetGoDoNotAddUp() {
        assertTrue(number("SELECT SUM(LENGTH(REPEAT(S, 5000))) FROM T") > 90_000_000L);
        assertEquals(30_000_000L, number("""
            EXECUTE IMMEDIATE $$
            DECLARE
                V VARCHAR;
                N INT DEFAULT 0;
            BEGIN
                FOR I IN 1 TO 60 DO
                    V := REPEAT('x', 500000);
                    N := N + LENGTH(V);
                END FOR;
                RETURN N;
            END $$
            """));
        // What one row's frame or one group gathers is let go before the next one's.
        assertEquals(4000L, number("SELECT COUNT(C) FROM (SELECT N, MEDIAN(LENGTH(S)) OVER (PARTITION BY N % 2000) C"
            + " FROM T)"));
        assertEquals(3999L, number("SELECT COUNT(C) FROM (SELECT N, STDDEV(N + 1) OVER (ORDER BY N ROWS BETWEEN"
            + " 500 PRECEDING AND CURRENT ROW) C FROM T)"));
        assertEquals(4000L, number("SELECT COUNT(*) FROM (SELECT N, COUNT(DISTINCT REPEAT(S, 200)) C FROM T GROUP BY N"
            + " HAVING COUNT(DISTINCT REPEAT(S, 201)) = 1)"));
        assertEquals(20000L, number("SELECT LENGTH(REDUCE(ARRAY_GENERATE_RANGE(0, 2000), '', (ACC, X) ->"
            + " ACC || 'abcdefghij'))"));
    }

    @Test
    public void relationsReadOneAfterAnotherDoNotAddUp() {
        assertEquals(48000L, number("""
            EXECUTE IMMEDIATE $$
            DECLARE
                C INT DEFAULT 0;
                SUM_OF INT DEFAULT 0;
            BEGIN
                FOR I IN 1 TO 12 DO
                    SELECT COUNT(*) INTO :C FROM (SELECT REPEAT(S, 60) V FROM T) X;
                    SUM_OF := SUM_OF + C;
                END FOR;
                RETURN SUM_OF;
            END $$
            """));
        assertEquals(1L, number("""
            EXECUTE IMMEDIATE $$
            DECLARE
                A RESULTSET;
            BEGIN
                FOR I IN 1 TO 12 DO
                    A := (SELECT REPEAT(S, 40) V FROM T);
                END FOR;
                RETURN 1;
            END $$
            """));
    }

    @Test
    public void rowsOfTablesAndClonesCountForLittle() {
        engine.execute("CREATE TABLE W (N INT, V VARCHAR)");
        for (int batch = 0; batch < 3; batch++) {
            engine.execute("INSERT INTO W SELECT N, REPEAT(S, 100) FROM T");
        }
        engine.execute("CREATE TABLE W2 CLONE W");
        assertEquals(12000L, number("SELECT COUNT(*) FROM (SELECT * FROM W ORDER BY V DESC)"));
        assertEquals(6000L, number("SELECT COUNT(*) FROM (SELECT * FROM W WHERE N < 1000 UNION ALL"
            + " SELECT * FROM W2 WHERE N < 1000)"));
        assertEquals(12000L, number("SELECT COUNT(*) FROM (WITH C AS (SELECT * FROM W) SELECT * FROM C)"));
        engine.execute("DELETE FROM W2 WHERE N >= 0");
        assertEquals(0L, number("SELECT COUNT(*) FROM W2"));
    }
}
