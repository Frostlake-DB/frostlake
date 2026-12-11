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

package dev.frostlake.features;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A pipe over a streaming source — {@code COPY INTO t FROM (SELECT … FROM TABLE(DATA_SOURCE(TYPE =>
 * 'STREAMING')))}, with or without {@code CLUSTER_AT_INGEST_TIME} — is created, listed, described, scripted and
 * dropped as any pipe is, and loads nothing: no streaming client reaches the engine. The cells that hold the
 * engine's own sentences, for what the documentation leaves unsaid, run on the embedded engine only.
 */
public class StreamingPipeTest extends BaseDatabaseTest {

    private static final String ENGINE_SENTENCE = "the sentence is the engine's own";

    @BeforeEach
    public void createTarget() {
        engine.execute("CREATE TABLE st (a VARIANT, b VARCHAR, c TIMESTAMP_NTZ) CLUSTER BY (b)");
    }

    private RuntimeException refused(final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        });
    }

    @Test
    public void aBasicStreamingPipeIsCreatedAndListed() {
        engine.execute("CREATE OR REPLACE PIPE sp AS COPY INTO st"
            + " FROM (SELECT $1, $1:c1, $1:ts FROM TABLE(DATA_SOURCE(TYPE => 'STREAMING')))");
        final ResultSet listed = engine.executeQuery("SHOW PIPES LIKE 'sp'");
        assertEquals(1, listed.getRowCount());
        final Row row = listed.getRows().get(0);
        assertTrue(cell(listed, row, "definition").toUpperCase(Locale.ROOT).contains("DATA_SOURCE"),
            cell(listed, row, "definition"));
        assertEquals(1, engine.executeQuery("DESCRIBE PIPE sp").getRowCount());
        assertEquals(0L, ((Number) engine.executeQuery("SELECT COUNT(*) FROM st").getRows().get(0).getValue(0))
            .longValue());
    }

    @Test
    public void transformationsAColumnListAndPreClusteringAreTaken() {
        engine.execute("""
            create pipe if not exists sp2
            as
            copy into st (a, b, c)
            from (
                select
                    parse_json($1:SRC) as a, $1:field1::STRING as b, CURRENT_TIMESTAMP() as c
                from table (data_source(type => 'streaming'))
            )
            cluster_at_ingest_time = true;
            """);
        // IF NOT EXISTS leaves the pipe that is there.
        engine.execute("CREATE PIPE IF NOT EXISTS sp2 AS COPY INTO st"
            + " FROM (SELECT $1, $1:c1, $1:ts FROM TABLE(DATA_SOURCE(TYPE => 'STREAMING')))");
        final ResultSet listed = engine.executeQuery("SHOW PIPES LIKE 'sp2'");
        assertEquals(1, listed.getRowCount());
        assertTrue(cell(listed, listed.getRows().get(0), "definition").contains("cluster_at_ingest_time"));
    }

    @Test
    public void theDefinitionIsScriptedBack() {
        engine.execute("CREATE PIPE sp3 AS COPY INTO st (a) FROM (SELECT $1 FROM TABLE(DATA_SOURCE(TYPE =>"
            + " 'STREAMING'))) CLUSTER_AT_INGEST_TIME = TRUE");
        final String ddl = engine.executeQuery("SELECT GET_DDL('PIPE', 'sp3')").getRows().get(0).getValue(0)
            .toString();
        assertTrue(ddl.contains("DATA_SOURCE(TYPE => 'STREAMING')"), ddl);
        assertTrue(ddl.contains("CLUSTER_AT_INGEST_TIME = TRUE"), ddl);
        engine.execute("DROP PIPE sp3");
        engine.execute(ddl);
        assertEquals(1, engine.executeQuery("SHOW PIPES LIKE 'sp3'").getRowCount());
    }

    @Test
    public void theTargetTableHasToExist() {
        final RuntimeException missing = refused("CREATE PIPE sp4 AS COPY INTO no_such_table"
            + " FROM (SELECT $1 FROM TABLE(DATA_SOURCE(TYPE => 'STREAMING')))");
        assertTrue(missing.getMessage().contains("does not exist"), missing.getMessage());
        assertEquals(0, engine.executeQuery("SHOW PIPES LIKE 'sp4'").getRowCount());
    }

    @Test
    public void aStreamingPipeIsPausedAndDropped() {
        engine.execute("CREATE PIPE sp5 AS COPY INTO st FROM (SELECT $1, $1:c1, $1:ts FROM"
            + " TABLE(DATA_SOURCE(TYPE => 'STREAMING')))");
        engine.execute("ALTER PIPE sp5 SET PIPE_EXECUTION_PAUSED = TRUE");
        final String status = engine.executeQuery("SELECT SYSTEM$PIPE_STATUS('sp5')").getRows().get(0).getValue(0)
            .toString();
        assertTrue(status.contains("PAUSED"), status);
        engine.execute("DROP PIPE sp5");
        assertEquals(0, engine.executeQuery("SHOW PIPES LIKE 'sp5'").getRowCount());
    }

    @Test
    public void anotherFunctionOrAnotherTypeIsNoStreamingSource() {
        Assumptions.assumeFalse(isLiveSnowflake(), ENGINE_SENTENCE);
        final RuntimeException function = refused("CREATE PIPE sp6 AS COPY INTO st"
            + " FROM (SELECT $1 FROM TABLE(OTHER_SOURCE(TYPE => 'STREAMING')))");
        assertTrue(function.getMessage().contains("Unknown table function OTHER_SOURCE"), function.getMessage());
        final RuntimeException type = refused("CREATE PIPE sp6 AS COPY INTO st"
            + " FROM (SELECT $1 FROM TABLE(DATA_SOURCE(TYPE => 'FILES')))");
        assertTrue(type.getMessage().contains("TYPE => 'STREAMING' is expected"), type.getMessage());
        final RuntimeException none = refused("CREATE PIPE sp6 AS COPY INTO st"
            + " FROM (SELECT $1 FROM TABLE(DATA_SOURCE()))");
        assertTrue(none.getMessage().contains("TYPE => 'STREAMING' is expected"), none.getMessage());
        assertEquals(0, engine.executeQuery("SHOW PIPES LIKE 'sp6'").getRowCount());
    }

    @Test
    public void theSourceIsReadByAPipeOnly() {
        Assumptions.assumeFalse(isLiveSnowflake(), ENGINE_SENTENCE);
        final RuntimeException statement = refused("COPY INTO st"
            + " FROM (SELECT $1, $1:c1, $1:ts FROM TABLE(DATA_SOURCE(TYPE => 'STREAMING')))");
        assertTrue(statement.getMessage().contains("supported only in the COPY statement of a pipe definition"),
            statement.getMessage());
        engine.execute("CREATE PIPE sp7 AS COPY INTO st FROM (SELECT $1, $1:c1, $1:ts FROM"
            + " TABLE(DATA_SOURCE(TYPE => 'STREAMING')))");
        final RuntimeException refresh = refused("ALTER PIPE sp7 REFRESH");
        assertTrue(refresh.getMessage().contains("cannot be refreshed"), refresh.getMessage());
    }

    @Test
    public void aStagedLoadTakesThePreClusteringOptionAsABoolean() throws Exception {
        Assumptions.assumeFalse(isLiveSnowflake(), "reads a stage of the embedded engine");
        engine.execute("CREATE STAGE cs");
        engine.execute("CREATE TABLE one (v VARCHAR)");
        stageLocalFile("cs", "one.csv", "x\n");
        engine.execute("COPY INTO one FROM @cs CLUSTER_AT_INGEST_TIME = TRUE");
        assertEquals(1, engine.executeQuery("SELECT * FROM one").getRowCount());
        final RuntimeException text = refused("COPY INTO one FROM @cs CLUSTER_AT_INGEST_TIME = 'yes' FORCE = TRUE");
        assertFalse(text.getMessage().isEmpty());
    }

    @Test
    public void aCopiedEngineKeepsThePipeStreaming() throws Exception {
        Assumptions.assumeFalse(isLiveSnowflake() || sessionLivesElsewhere(), "copies the embedded engine");
        engine.execute("CREATE PIPE sp8 AS COPY INTO st FROM (SELECT $1, $1:c1, $1:ts FROM"
            + " TABLE(DATA_SOURCE(TYPE => 'STREAMING')))");
        final DatabaseEngine copy = engine.cloneInstance();
        try {
            final RuntimeException refresh = assertThrows(RuntimeException.class, new Executable() {
                @Override
                public void execute() {
                    copy.execute("ALTER PIPE test_db.test_schema.sp8 REFRESH");
                }
            });
            assertTrue(refresh.getMessage().contains("cannot be refreshed"), refresh.getMessage());
        } finally {
            copy.shutdown();
        }
    }
}
