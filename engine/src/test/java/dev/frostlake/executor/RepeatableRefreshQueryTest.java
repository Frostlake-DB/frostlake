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
package dev.frostlake.executor;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.metastore.model.DynamicTable;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Which queries of a dynamic table answer the same rows for as long as their inputs' rows stay - the ones a refresh
 * may leave unread when no input changed - and what their answer depends on beside those rows.
 */
public class RepeatableRefreshQueryTest extends BaseDatabaseTest {

    @Override
    protected void setupTest() {
        Assumptions.assumeFalse(isLiveSnowflake(), "reads what the engine keeps of its own");
        engine.execute("CREATE WAREHOUSE IF NOT EXISTS rq_wh");
        engine.execute("CREATE TABLE base (a INT, b VARCHAR, arr ARRAY, src VARIANT)");
        engine.execute("CREATE TABLE base2 (a INT, c VARCHAR)");
        engine.execute("CREATE VIEW v_base AS SELECT a, b FROM base WHERE a > 0");
        engine.execute("CREATE VIEW v_over AS SELECT a FROM v_base");
        engine.execute("CREATE VIEW v_clock AS SELECT a, CURRENT_DATE() d FROM base");
        engine.execute("CREATE DYNAMIC TABLE dt_up TARGET_LAG = '1 day' WAREHOUSE = rq_wh AS SELECT a, b FROM base");
        engine.execute("CREATE SEQUENCE seq1");
        engine.execute("CREATE STREAM strm ON TABLE base2");
        engine.execute("CREATE VIEW v_stream AS SELECT a FROM strm");
        engine.execute("CREATE STAGE stg");
        engine.execute("CREATE FUNCTION twice(x INT) RETURNS INT AS 'x * 2'");
        engine.execute("CREATE MATERIALIZED VIEW mv AS SELECT a FROM base2");
        engine.execute("CREATE TABLE masked_t (a INT, b VARCHAR)");
        engine.execute("CREATE MASKING POLICY rq_mp AS (v VARCHAR) RETURNS VARCHAR -> '***'");
        engine.execute("ALTER TABLE masked_t MODIFY COLUMN b SET MASKING POLICY rq_mp");
        engine.execute("CREATE VIEW v_masked AS SELECT a, b FROM masked_t");
        engine.execute("CREATE TABLE filtered_t (a INT, n VARCHAR)");
        engine.execute("CREATE ROW ACCESS POLICY rq_rp AS (n VARCHAR) RETURNS BOOLEAN -> n = CURRENT_ROLE()");
        engine.execute("ALTER TABLE filtered_t ADD ROW ACCESS POLICY rq_rp ON (n)");
        engine.execute("SET rq_v = 1");
    }

    private String definitions(final String query) {
        return RepeatableRefreshQuery.definitions(engine.getCatalog(), engine.getFunctionRegistry(),
            engine.getStorageEngine(), "TEST_DB", "TEST_SCHEMA", new DynamicTable("JUDGED", query, "1 day", "RQ_WH"));
    }

    @Test
    public void aQueryOverTablesViewsAndDynamicTablesWithBuiltInFunctionsIsRepeatable() {
        final String[] repeatable = {
            "SELECT a, b FROM base",
            "SELECT a, UPPER(b) AS u, a + 1 AS n, b || 'x', CASE WHEN a > 1 THEN 'x' END, CAST(a AS VARCHAR),"
                + " a::NUMBER(10,2), COALESCE(b, '-'), IFF(a > 1, 1, 2) FROM base WHERE a > 0 AND b LIKE 'x%'",
            "SELECT a, b FROM base QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY a ORDER BY b DESC)",
            "SELECT a, COUNT(*), SUM(a), MAX(b), ARRAY_AGG(b) FROM base GROUP BY a",
            "SELECT v.a FROM v_base v",
            "SELECT a FROM v_over",
            "SELECT a FROM dt_up",
            "SELECT t.a, f.value::VARCHAR FROM base t, LATERAL FLATTEN(input => t.arr) f",
            "SELECT t.a, f.value FROM base t, TABLE(FLATTEN(input => t.arr)) f",
            "SELECT t.a, s.value FROM base t, LATERAL SPLIT_TO_TABLE(t.b, ',') s",
            "SELECT a FROM (SELECT a FROM base) s",
            "WITH c AS (SELECT a FROM base) SELECT a FROM c",
            "SELECT a FROM base UNION ALL SELECT a FROM base2",
            "SELECT x.a, y.c FROM base x JOIN base2 y ON x.a = y.a",
            "SELECT a, TRANSFORM(arr, o -> o:k) FROM base",
            "SELECT a FROM base WHERE a IN (SELECT a FROM base2)",
            "SELECT a, src:k::VARCHAR, src:k.j::TIMESTAMP_NTZ, src:k::OBJECT FROM base",
            "SELECT a, TO_CHAR(a), DATEADD(day, a, '2024-01-01'::DATE), MD5(b), HASH(a, b) FROM base",
            "SELECT a FROM test_db.test_schema.base",
        };
        for (final String query : repeatable) {
            assertNotNull(definitions(query), query);
        }
    }

    @Test
    public void aQueryThatReadsMoreThanItsInputsRowsIsReadAtEveryRefresh() {
        final String[] moving = {
            "SELECT a, CURRENT_TIMESTAMP() FROM base",
            "SELECT a, CURRENT_TIMESTAMP FROM base",
            "SELECT a, CURRENT_DATE FROM base",
            "SELECT a, LOCALTIMESTAMP FROM base",
            "SELECT a, SYSDATE() FROM base",
            "SELECT a, GETDATE() FROM base",
            "SELECT a, CURRENT_USER() FROM base",
            "SELECT a, CURRENT_ROLE FROM base",
            "SELECT a, CURRENT_SCHEMA() FROM base",
            "SELECT a FROM base WHERE b = CURRENT_USER",
            "SELECT a, RANDOM() FROM base",
            "SELECT a, UNIFORM(1, 10, 5) FROM base",
            "SELECT a, UUID_STRING() FROM base",
            "SELECT a, SEQ4() FROM base",
            "SELECT a, seq1.NEXTVAL FROM base",
            "SELECT a, twice(a) FROM base",
            "SELECT a, test_db.test_schema.twice(a) FROM base",
            "SELECT a, test_db.test_schema.upper(b) FROM base",
            "SELECT a, $rq_v FROM base",
            "SELECT a, GETVARIABLE('RQ_V') FROM base",
            "SELECT a, LAST_QUERY_ID() FROM base",
            "SELECT a, SYSTEM$TYPEOF(a) FROM base",
            "SELECT a, ENCRYPT(b, 'k') FROM base",
            "SELECT a FROM strm",
            "SELECT a FROM v_stream",
            "SELECT a FROM mv",
            "SELECT $1 FROM @stg",
            "SELECT relative_path FROM DIRECTORY(@stg)",
            "SELECT a FROM base AT(OFFSET => -1)",
            "SELECT a FROM base SAMPLE (10)",
            "SELECT a FROM base TABLESAMPLE (5 ROWS)",
            "SELECT SEQ4() s FROM TABLE(GENERATOR(ROWCOUNT => 3))",
            "SELECT seq FROM base, TABLE(GENERATOR(ROWCOUNT => 3))",
            "SELECT * FROM TABLE(RESULT_SCAN(LAST_QUERY_ID()))",
            "SELECT a FROM IDENTIFIER('base')",
            "SELECT a FROM TABLE('base')",
            "SELECT a FROM v_clock",
            "SELECT a FROM (SELECT a, CURRENT_DATE() d FROM base)",
            "WITH c AS (SELECT a FROM base WHERE b = CURRENT_USER()) SELECT a FROM c",
            "SELECT a FROM base WHERE a IN (SELECT a FROM strm)",
            "SELECT a, b FROM masked_t",
            "SELECT a FROM v_masked",
            "SELECT a FROM filtered_t",
            "SELECT table_name FROM information_schema.tables",
            "SELECT a FROM missing_table",
            "SELECT a FROM missing_schema.base",
            "WITH base2 AS (SELECT a FROM base) SELECT a FROM base2",
        };
        for (final String query : moving) {
            assertNull(definitions(query), query);
        }
    }

    @Test
    public void theDefinitionsFollowAViewsTextThroughTheViewsThatReadIt() {
        final String direct = definitions("SELECT a FROM v_base");
        final String through = definitions("SELECT a FROM v_over");
        final String beside = definitions("SELECT a FROM base2");
        engine.execute("CREATE OR REPLACE VIEW v_base AS SELECT a, b FROM base WHERE a > 5");
        assertNotEquals(direct, definitions("SELECT a FROM v_base"));
        assertNotEquals(through, definitions("SELECT a FROM v_over"));
        assertEquals(beside, definitions("SELECT a FROM base2"));
    }

    @Test
    public void theDefinitionsFollowATablesColumns() {
        final String before = definitions("SELECT * FROM base2");
        final String beside = definitions("SELECT a FROM base");
        engine.execute("INSERT INTO base2 VALUES (1, 'x')");
        assertEquals(before, definitions("SELECT * FROM base2"));
        engine.execute("ALTER TABLE base2 ADD COLUMN d INT");
        assertNotEquals(before, definitions("SELECT * FROM base2"));
        assertEquals(beside, definitions("SELECT a FROM base"));
    }

    @Test
    public void theDefinitionsFollowWhatADynamicTableBehindTheQueryNames() {
        engine.execute("CREATE VIEW v_mid AS SELECT a FROM dt_up");
        engine.execute("CREATE DYNAMIC TABLE dt_mid TARGET_LAG = '1 day' WAREHOUSE = rq_wh AS SELECT a FROM v_mid");
        final String before = definitions("SELECT a FROM dt_mid");
        assertNotNull(before);
        engine.execute("CREATE OR REPLACE VIEW v_mid AS SELECT a FROM base2");
        assertNotEquals(before, definitions("SELECT a FROM dt_mid"));
    }

    @Test
    public void aTagThatMasksAColumnOfAnInputLeavesTheQueryToBeRead() {
        assertNotNull(definitions("SELECT a, c FROM base2"));
        engine.execute("CREATE TAG rq_tag");
        engine.execute("ALTER TAG rq_tag SET MASKING POLICY rq_mp");
        engine.execute("ALTER TABLE base2 SET TAG rq_tag = 'x'");
        assertNull(definitions("SELECT a, c FROM base2"));
    }
}
