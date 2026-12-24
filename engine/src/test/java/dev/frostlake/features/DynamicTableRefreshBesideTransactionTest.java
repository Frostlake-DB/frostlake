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

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A refresh that finds no input changed reads nothing - and a row another session's transaction commits is an input
 * changed: the refresh after the commit reads it, whether a refresh ran while the transaction was open or not, and
 * a transaction rolled back leaves nothing new. The same with statements applied one at a time and beside each other.
 */
public class DynamicTableRefreshBesideTransactionTest {

    private ConcurrentDatabaseEngine engine;
    private SessionContext refresher;
    private SessionContext writer;

    private void start(final boolean parallelWrites) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        refresher = engine.createSession();
        engine.execute("CREATE DATABASE d", refresher);
        engine.execute("USE d.PUBLIC", refresher);
        engine.execute("CREATE WAREHOUSE w", refresher);
        engine.execute("CREATE TABLE t (k INT)", refresher);
        engine.execute("INSERT INTO t VALUES (1)", refresher);
        engine.execute("CREATE DYNAMIC TABLE dt TARGET_LAG = '1 hour' WAREHOUSE = w REFRESH_MODE = INCREMENTAL AS"
            + " SELECT k, k * 2 AS twice FROM t", refresher);
        writer = engine.createSession();
        engine.execute("USE d.PUBLIC", writer);
    }

    @AfterEach
    public void tearDown() {
        if (engine != null) {
            engine.shutdown();
        }
    }

    private String refresh() {
        return String.valueOf(engine.executeQuery("ALTER DYNAMIC TABLE dt REFRESH", refresher).getRows().get(0)
            .getValue(1));
    }

    private List<String> held() {
        final List<String> out = new ArrayList<>();
        for (final Row row : engine.executeQuery("SELECT k, twice FROM dt ORDER BY 1", refresher).getRows()) {
            out.add(row.getValue(0) + "|" + row.getValue(1));
        }
        return out;
    }

    private void aCommittedRowIsReadByTheRefreshAfterTheCommit(final boolean parallelWrites) {
        start(parallelWrites);
        assertEquals("No new data", refresh());
        engine.execute("BEGIN", writer);
        engine.execute("INSERT INTO t VALUES (2)", writer);
        engine.execute("COMMIT", writer);
        assertEquals("{\"insertedRows\":1,\"copiedRows\":0,\"deletedRows\":0}", refresh());
        assertEquals(Arrays.asList("1|2", "2|4"), held());
        engine.execute("BEGIN", writer);
        engine.execute("INSERT INTO t VALUES (3)", writer);
        engine.execute("ROLLBACK", writer);
        assertEquals("No new data", refresh());
        assertEquals(Arrays.asList("1|2", "2|4"), held());
        engine.execute("BEGIN", writer);
        engine.execute("UPDATE t SET k = 5 WHERE k = 2", writer);
        engine.execute("DELETE FROM t WHERE k = 1", writer);
        engine.execute("COMMIT", writer);
        assertEquals("{\"insertedRows\":1,\"copiedRows\":0,\"deletedRows\":2}", refresh());
        assertEquals(Arrays.asList("5|10"), held());
        assertEquals("No new data", refresh());
    }

    private void aRowCommittedAfterARefreshIsReadByTheNext(final boolean parallelWrites) {
        start(parallelWrites);
        engine.execute("BEGIN", writer);
        engine.execute("INSERT INTO t VALUES (2)", writer);
        // The row is not committed: the refresh reads the table as it stands for every other session.
        assertEquals("No new data", refresh());
        assertEquals(Arrays.asList("1|2"), held());
        engine.execute("COMMIT", writer);
        assertEquals("{\"insertedRows\":1,\"copiedRows\":0,\"deletedRows\":0}", refresh());
        assertEquals(Arrays.asList("1|2", "2|4"), held());
        engine.execute("BEGIN", writer);
        engine.execute("DELETE FROM t WHERE k = 1", writer);
        assertEquals("No new data", refresh());
        engine.execute("ROLLBACK", writer);
        assertEquals("No new data", refresh());
        assertEquals(Arrays.asList("1|2", "2|4"), held());
    }

    @Test
    public void aRowCommittedAfterARefreshIsReadByTheNext() {
        aRowCommittedAfterARefreshIsReadByTheNext(false);
    }

    @Test
    public void aRowCommittedAfterARefreshIsReadByTheNextWhereStatementsApplyBesideEachOther() {
        aRowCommittedAfterARefreshIsReadByTheNext(true);
    }

    @Test
    public void aCommittedRowIsReadByTheRefreshAfterTheCommit() {
        aCommittedRowIsReadByTheRefreshAfterTheCommit(false);
    }

    @Test
    public void aCommittedRowIsReadByTheRefreshAfterTheCommitWhereStatementsApplyBesideEachOther() {
        aCommittedRowIsReadByTheRefreshAfterTheCommit(true);
    }
}
