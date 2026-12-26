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

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.executor.operators.ChunkSkipping;
import dev.frostlake.http.SessionContext;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A masking policy applies wherever its column is referenced, in a statement that writes as in a query: the conditions
 * of an UPDATE, a DELETE and a MERGE and the values they write read the policy's answers, so no count tells the values
 * behind it. The row written keeps the stored value of every column the statement does not set, and a role the policy
 * exempts writes by the values themselves.
 */
public class MaskedColumnsInWritesTest {

    private static final String DEFAULT = "default";
    private static final String PARALLEL = "parallel writes";
    private static final String IMMEDIATE = "writes applied at once";

    private ConcurrentDatabaseEngine engine;
    private SessionContext session;

    private void open(final String mode) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(PARALLEL.equals(mode)));
        if (IMMEDIATE.equals(mode)) {
            properties.setProperty("transaction.deferredApply", "false");
        }
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        session = engine.createSession();
        run("CREATE DATABASE d");
        run("USE d.PUBLIC");
        run("CREATE TABLE m (id INT, v INT, w VARCHAR)");
        run("INSERT INTO m VALUES (1, 7, 'a'), (2, 8, 'b'), (3, 9, 'c')");
        run("CREATE TABLE s (id INT, v INT)");
        run("INSERT INTO s VALUES (1, 7), (2, 1000)");
        run("CREATE MASKING POLICY hidden AS (x INT) RETURNS INT -> CASE WHEN CURRENT_ROLE() = 'ACCOUNTADMIN' THEN x"
            + " ELSE 1000 END");
        run("CREATE TAG secret");
        run("ALTER TAG secret SET MASKING POLICY hidden");
        run("USE ROLE SYSADMIN");
    }

    @AfterEach
    public void shutDown() {
        if (engine != null) {
            engine.shutdown();
        }
    }

    /** A statement's rows, or its refusal on one line. */
    private String run(final String sql) {
        final StringBuilder out = new StringBuilder();
        final ExecutionResult result;
        try {
            result = engine.execute(sql, session);
        } catch (final RuntimeException refused) {
            return "REFUSED " + String.valueOf(refused.getMessage()).replace("\n", " | ");
        }
        if (!result.isSuccess()) {
            return "REFUSED " + result.getErrorMessage().replace("\n", " | ");
        }
        for (final ResultSet rows : result.getResultSets()) {
            for (final Row row : rows.getRows()) {
                out.append(row.getValues());
            }
        }
        return out.toString();
    }

    /** The rows as they are stored, which the exempt role reads. */
    private String stored(final String table) {
        run("USE ROLE ACCOUNTADMIN");
        final String rows = run("SELECT * FROM " + table + " ORDER BY 1");
        run("USE ROLE SYSADMIN");
        return rows;
    }

    private void assertWrites(final String[][] statements) {
        for (final String[] statement : statements) {
            assertEquals(statement[1], run(statement[0]), statement[0]);
        }
    }

    /** Every kind of statement over the target {@code m}, whose {@code v} the session sees as 1000. */
    private void assertTargetIsWrittenAsSeen() {
        assertWrites(new String[][] {
            {"UPDATE m SET w = 'x' WHERE v < 100", "[0, 0]"},
            {"UPDATE m SET w = 'x' WHERE v BETWEEN 7 AND 8 OR v IS NULL", "[0, 0]"},
            {"DELETE FROM m WHERE v < 100", "[0]"},
            {"DELETE FROM m WHERE v IN (SELECT v FROM s WHERE id = 1)", "[0]"},
            {"DELETE FROM m USING s WHERE m.v = s.v AND s.id = 1", "[0]"},
            {"UPDATE m SET w = 'x' FROM s WHERE m.v = s.v AND s.id = 1", "[0, 0]"},
            {"MERGE INTO m USING (SELECT * FROM s WHERE id = 1) s ON m.v = s.v WHEN MATCHED THEN DELETE", "[0]"},
            {"MERGE INTO m USING s ON m.id = s.id WHEN MATCHED AND m.v < 100 THEN DELETE", "[0]"},
            {"MERGE INTO m USING s ON m.id = s.id WHEN MATCHED AND m.v < 100 THEN UPDATE SET w = 'x'", "[0]"},
            {"MERGE INTO m USING (SELECT 1 i, 'p' t UNION ALL SELECT 1, 'q') q ON m.id = q.i WHEN MATCHED THEN UPDATE"
                + " SET w = q.t",
                "REFUSED Duplicate row detected during DML action | Row Values: [1, 1000, \"a\"]"},
            {"UPDATE m SET w = 'u' WHERE v = 1000 AND id = 1", "[1, 0]"},
            {"UPDATE m SET w = v::VARCHAR WHERE id = 2", "[1, 0]"},
            {"UPDATE m SET w = m.v || '/' || s.v FROM s WHERE m.id = s.id AND m.id = 1", "[1, 0]"},
        });
        assertEquals("[1, 7, 1000/7][2, 8, 1000][3, 9, c]", stored("m"));
        assertWrites(new String[][] {
            {"MERGE INTO m USING s ON m.v = s.v AND m.id < 3 WHEN MATCHED THEN UPDATE SET w = 'g' || m.v WHEN NOT MATCHED"
                + " THEN INSERT VALUES (s.id + 10, s.v, 'n')", "[1, 2]"},
        });
        assertEquals("[1, 7, g1000][2, 8, g1000][3, 9, c][11, 7, n]", stored("m"));
        // A column set from what the session sees of it is written so, and only where it is set.
        assertWrites(new String[][] {
            {"UPDATE m SET v = v + 1 WHERE id = 1", "[1, 0]"},
            {"UPDATE m SET id = id WHERE id > 1", "[3, 0]"},
            {"DELETE FROM m WHERE v = 1000 AND id = 11", "[1]"},
        });
        assertEquals("[1, 1001, g1000][2, 8, g1000][3, 9, c]", stored("m"));
    }

    @ParameterizedTest
    @ValueSource(strings = {DEFAULT, PARALLEL, IMMEDIATE})
    public void aPolicyAttachedToTheTargetsColumn(final String mode) {
        open(mode);
        run("ALTER TABLE m MODIFY COLUMN v SET MASKING POLICY hidden");
        assertTargetIsWrittenAsSeen();
    }

    @ParameterizedTest
    @ValueSource(strings = {DEFAULT, PARALLEL, IMMEDIATE})
    public void aPolicyGivenByATagOfTheTargetsColumn(final String mode) {
        open(mode);
        run("ALTER TABLE m MODIFY COLUMN v SET TAG secret = 'x'");
        assertTargetIsWrittenAsSeen();
    }

    @ParameterizedTest
    @ValueSource(strings = {DEFAULT, PARALLEL, IMMEDIATE})
    public void aRowTheTransactionWroteIsSeenMaskedToo(final String mode) {
        open(mode);
        run("ALTER TABLE m MODIFY COLUMN v SET MASKING POLICY hidden");
        run("BEGIN");
        assertWrites(new String[][] {
            {"INSERT INTO m VALUES (4, 10, 'd')", "[1]"},
            {"UPDATE m SET w = 'x' WHERE id = 3", "[1, 0]"},
            {"UPDATE m SET w = 'y' WHERE v < 100", "[0, 0]"},
            {"DELETE FROM m WHERE v < 100", "[0]"},
            {"UPDATE m SET w = 'z' WHERE v = 1000 AND id > 2", "[2, 0]"},
            {"DELETE FROM m WHERE v = 1000 AND id = 2", "[1]"},
        });
        run("COMMIT");
        assertEquals("[1, 7, a][3, 9, z][4, 10, z]", stored("m"));
    }

    @ParameterizedTest
    @ValueSource(strings = {DEFAULT, PARALLEL, IMMEDIATE})
    public void anExemptRoleWritesByTheValues(final String mode) {
        open(mode);
        run("ALTER TABLE m MODIFY COLUMN v SET MASKING POLICY hidden");
        run("USE ROLE ACCOUNTADMIN");
        assertWrites(new String[][] {
            {"UPDATE m SET v = v + 1 WHERE v < 8", "[1, 0]"},
            {"DELETE FROM m USING s WHERE m.v = s.v + 1", "[2]"},
            {"MERGE INTO m USING s ON m.v = s.v + 2 WHEN MATCHED AND m.v = 9 THEN UPDATE SET v = m.v + s.v", "[1]"},
            {"SELECT * FROM m", "[3, 16, c]"},
        });
    }

    /** Every kind of statement reading the source {@code x}, whose {@code v} the session sees as 1000. */
    private void assertSourceIsReadAsSeen() {
        assertWrites(new String[][] {
            {"UPDATE s SET v = 0 FROM x WHERE s.v = x.v AND x.id = 1 AND s.id = 1", "[0, 0]"},
            {"DELETE FROM s USING x WHERE s.id = x.id AND x.v < 100", "[0]"},
            {"MERGE INTO s USING x ON s.v = x.v AND s.id = 1 WHEN MATCHED THEN DELETE", "[0]"},
            {"MERGE INTO s USING x ON s.id = x.id WHEN MATCHED AND x.v < 100 THEN DELETE", "[0]"},
            {"MERGE INTO s USING x ON s.id = x.id WHEN NOT MATCHED AND x.v < 100 THEN INSERT VALUES (x.id, x.v)", "[0]"},
            {"MERGE INTO s USING x ON s.id = x.id WHEN MATCHED AND s.id = 1 THEN UPDATE SET v = x.v WHEN NOT MATCHED THEN"
                + " INSERT VALUES (x.id, x.v)", "[1, 1]"},
            {"SELECT * FROM s ORDER BY 1", "[1, 1000][2, 1000][3, 1000]"},
            {"UPDATE s SET v = x.v + 1 FROM x WHERE s.id = x.id AND s.id = 3", "[1, 0]"},
            {"INSERT INTO s SELECT id + 10, v FROM x WHERE v = 1000 AND id = 1", "[1]"},
            {"INSERT INTO s SELECT id + 20, v FROM x WHERE v < 100", "[0]"},
            {"SELECT * FROM s ORDER BY 1", "[1, 1000][2, 1000][3, 1001][11, 1000]"},
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {DEFAULT, PARALLEL, IMMEDIATE})
    public void aSourceMaskedOnItsTable(final String mode) {
        open(mode);
        run("CREATE VIEW x AS SELECT id, v FROM m");
        run("ALTER TABLE m MODIFY COLUMN v SET MASKING POLICY hidden");
        assertSourceIsReadAsSeen();
    }

    @ParameterizedTest
    @ValueSource(strings = {DEFAULT, PARALLEL, IMMEDIATE})
    public void aSourceMaskedOnTheViewsOwnColumn(final String mode) {
        open(mode);
        run("CREATE VIEW x AS SELECT id, v FROM m");
        run("ALTER VIEW x MODIFY COLUMN v SET MASKING POLICY hidden");
        assertSourceIsReadAsSeen();
    }

    @ParameterizedTest
    @ValueSource(strings = {DEFAULT, PARALLEL, IMMEDIATE})
    public void aSourceMaskedByATagOfTheViewsOwnColumn(final String mode) {
        open(mode);
        run("CREATE VIEW x AS SELECT id, v FROM m");
        run("ALTER VIEW x MODIFY COLUMN v SET TAG secret = 'x'");
        assertSourceIsReadAsSeen();
    }

    @ParameterizedTest
    @ValueSource(strings = {DEFAULT, PARALLEL, IMMEDIATE})
    public void rowsAPolicyWithholdsAreNeitherWrittenNorRead(final String mode) {
        open(mode);
        run("CREATE ROW ACCESS POLICY visible AS (i INT) RETURNS BOOLEAN -> i < 3");
        run("ALTER TABLE m MODIFY COLUMN v SET MASKING POLICY hidden");
        run("ALTER TABLE m ADD ROW ACCESS POLICY visible ON (id)");
        assertWrites(new String[][] {
            {"UPDATE m SET w = 'x' WHERE v = 1000", "[2, 0]"},
            {"DELETE FROM m WHERE id = 3", "[0]"},
            {"MERGE INTO m USING (SELECT 3 id) q ON m.id = q.id WHEN MATCHED THEN DELETE", "[0]"},
            {"DELETE FROM m USING s WHERE m.v = s.v AND m.id <> 1", "[1]"},
            {"INSERT INTO s SELECT id + 50, v FROM m", "[1]"},
        });
        run("ALTER TABLE m DROP ROW ACCESS POLICY visible");
        assertEquals("[1, 7, x][3, 9, c]", stored("m"));
        assertEquals("[1, 7][2, 1000][51, 1000]", stored("s"));
    }

    @ParameterizedTest
    @ValueSource(strings = {DEFAULT, PARALLEL, IMMEDIATE})
    public void aMaskedClusteringKeySkipsNoChunk(final String mode) {
        open(mode);
        run("CREATE TABLE c (id INT, k INT) CLUSTER BY (k)");
        run("INSERT INTO c SELECT SEQ4(), FLOOR(SEQ4() / 1024) FROM TABLE(GENERATOR(ROWCOUNT => 4096))");
        run("ALTER TABLE c MODIFY COLUMN k SET MASKING POLICY hidden");
        final long read = ChunkSkipping.chunksRead();
        final long skipped = ChunkSkipping.chunksSkipped();
        assertWrites(new String[][] {
            {"UPDATE c SET id = id WHERE k = 2", "[0, 0]"},
            {"DELETE FROM c WHERE k > 100 AND id = 5", "[1]"},
            {"MERGE INTO c USING s ON c.k = 1000 AND c.id = s.id WHEN MATCHED THEN DELETE", "[2]"},
            {"MERGE INTO c USING s ON c.k = 3 AND c.id = s.id WHEN MATCHED THEN DELETE", "[0]"},
        });
        assertEquals("0 read, 0 skipped", (ChunkSkipping.chunksRead() - read) + " read, "
            + (ChunkSkipping.chunksSkipped() - skipped) + " skipped");
        run("ALTER TABLE c MODIFY COLUMN k UNSET MASKING POLICY");
        assertEquals("[4093]", run("SELECT COUNT(*) FROM c"));
    }

    @ParameterizedTest
    @ValueSource(strings = {DEFAULT, PARALLEL, IMMEDIATE})
    public void aPolicyThatFaultsRefusesTheConditionThatReadsIt(final String mode) {
        open(mode);
        run("CREATE MASKING POLICY broken AS (x INT) RETURNS INT -> x / 0");
        run("ALTER TABLE m MODIFY COLUMN v SET MASKING POLICY broken");
        assertWrites(new String[][] {
            {"UPDATE m SET w = 'x' WHERE v = 7", "REFUSED Division by zero"},
            {"DELETE FROM m WHERE v = 7", "REFUSED Division by zero"},
            {"UPDATE m SET w = 'x' WHERE id = 1", "[1, 0]"},
        });
        run("ALTER TABLE m MODIFY COLUMN v UNSET MASKING POLICY");
        assertEquals("[1, 7, x][2, 8, b][3, 9, c]", run("SELECT * FROM m ORDER BY id"));
    }
}
