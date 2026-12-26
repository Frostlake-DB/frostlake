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

package dev.frostlake.constraints;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Every key a table holds is held whole and by every statement: a hybrid table's UNIQUE key over part of its primary
 * key, and an ordinary table's keys where the engine is configured to enforce them ({@code
 * constraints.enforce.primaryKey}, {@code constraints.enforce.uniqueKey}), with DML applied at COMMIT or at once. A
 * refused statement leaves the keys as they were held.
 */
public class EnforcedKeysTest {

    private static final String ROWS = "SELECT LISTAGG(id || '=' || v, ',') WITHIN GROUP (ORDER BY id, v) FROM t";

    private DatabaseEngine engine;

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private void start(final boolean enforce, final boolean deferred) {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_CONSTRAINTS_ENFORCE_PRIMARY_KEY, String.valueOf(enforce));
        config.setProperty(EngineConfig.PROP_CONSTRAINTS_ENFORCE_UNIQUE_KEY, String.valueOf(enforce));
        config.setProperty(EngineConfig.PROP_TRANSACTION_DEFERRED_APPLY, String.valueOf(deferred));
        engine = new DatabaseEngine(config);
        engine.execute("CREATE DATABASE d");
        engine.execute("USE SCHEMA d.PUBLIC");
    }

    private String refusal(final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        }).getMessage();
    }

    private String first(final String sql) {
        final Row row = engine.executeQuery(sql).getRows().get(0);
        return String.valueOf(row.getValue(0));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void aHybridTablesUniqueKeyOverPartOfThePrimaryKeyIsHeld(final boolean deferred) {
        start(false, deferred);
        engine.execute("CREATE HYBRID TABLE hu (a INT, b INT, PRIMARY KEY (a, b), UNIQUE (a))");
        engine.execute("INSERT INTO hu VALUES (1, 1), (2, 1)");
        final String violated = "Duplicate key value violates unique constraint \"SYS_INDEX_HU_UNIQUE_A\"";
        assertEquals(violated, refusal("INSERT INTO hu VALUES (1, 2)"));
        assertEquals(violated, refusal("UPDATE hu SET a = 1, b = 5 WHERE a = 2"));
        assertEquals("Primary key already exists", refusal("INSERT INTO hu VALUES (1, 1)"));
        engine.execute("INSERT INTO hu VALUES (3, 1)");
        assertEquals("1:1,2:1,3:1", first("SELECT LISTAGG(a || ':' || b, ',') WITHIN GROUP (ORDER BY a, b) FROM hu"));
    }

    @Test
    public void aUniqueKeyOnOneColumnOfThePrimaryKeyIsHeldWhereItIsDeclaredOnTheColumn() {
        start(false, true);
        engine.execute("CREATE HYBRID TABLE hu (a INT, b INT UNIQUE, PRIMARY KEY (a, b))");
        engine.execute("INSERT INTO hu VALUES (1, 1)");
        assertEquals("Duplicate key value violates unique constraint \"SYS_INDEX_HU_UNIQUE_B\"",
            refusal("INSERT INTO hu VALUES (2, 1)"));
        engine.execute("INSERT INTO hu VALUES (1, 2)");
        assertEquals("2", first("SELECT COUNT(*) FROM hu"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void aRefusedUpdateLeavesTheKeysHeld(final boolean deferred) {
        start(true, deferred);
        engine.execute("CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR)");
        engine.execute("INSERT INTO t VALUES (1, 'a'), (2, 'b'), (3, 'c')");
        assertEquals("Duplicate primary key: 2", refusal("UPDATE t SET id = 2 WHERE id = 1"));
        assertEquals("Duplicate primary key: 9", refusal("UPDATE t SET id = 9"));
        assertEquals("1=a,2=b,3=c", first(ROWS));
        for (int id = 1; id <= 3; id++) {
            assertEquals("Duplicate primary key: " + id, refusal("INSERT INTO t VALUES (" + id + ", 'again')"));
        }
        engine.execute("UPDATE t SET id = id + 1");
        assertEquals("2=a,3=b,4=c", first(ROWS));
        for (int id = 2; id <= 4; id++) {
            assertEquals("Duplicate primary key: " + id, refusal("INSERT INTO t VALUES (" + id + ", 'again')"));
        }
        engine.execute("INSERT INTO t VALUES (1, 'free')");
        assertEquals("1=free,2=a,3=b,4=c", first(ROWS));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void anInsertOverwriteMayHoldTheKeysItReplaces(final boolean deferred) {
        start(true, deferred);
        engine.execute("CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR UNIQUE)");
        engine.execute("INSERT INTO t VALUES (5, 'a')");
        engine.execute("INSERT OVERWRITE INTO t VALUES (5, 'a'), (7, 'b')");
        assertEquals("5=a,7=b", first(ROWS));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void anUpdateHoldsAUniqueKeyAndAKeyOverSeveralColumnsIsOne(final boolean deferred) {
        start(true, deferred);
        engine.execute("CREATE TABLE p (id INT, a INT, b INT, UNIQUE (a, b), UNIQUE (id))");
        engine.execute("INSERT INTO p VALUES (1, 1, 1), (2, 1, 2), (3, NULL, 1), (4, NULL, 1)");
        assertEquals("Duplicate unique key on columns 'A, B': [1, 2]", refusal("INSERT INTO p VALUES (5, 1, 2)"));
        assertEquals("Duplicate unique key on columns 'A, B': [1, 1]", refusal("UPDATE p SET b = 1 WHERE id = 2"));
        assertEquals("Duplicate unique key on column 'ID': 4", refusal("UPDATE p SET id = 4 WHERE id = 3"));
        assertEquals("4", first("SELECT COUNT(DISTINCT id) FROM p"));
    }

    @Test
    public void aPrimaryKeyAddedDroppedOrRenamedIsHeldAsItStands() {
        start(true, true);
        engine.execute("CREATE TABLE t (id INT, v INT)");
        engine.execute("INSERT INTO t VALUES (1, 10), (2, 20)");
        engine.execute("ALTER TABLE t ADD PRIMARY KEY (id)");
        assertEquals("Duplicate primary key: 1", refusal("INSERT INTO t VALUES (1, 11)"));
        engine.execute("ALTER TABLE t DROP PRIMARY KEY");
        engine.execute("INSERT INTO t VALUES (1, 30)");
        engine.execute("ALTER TABLE t ADD PRIMARY KEY (v)");
        assertEquals("Duplicate primary key: 30", refusal("INSERT INTO t VALUES (9, 30)"));
        engine.execute("INSERT INTO t VALUES (2, 40)");
        engine.execute("ALTER TABLE t RENAME COLUMN v TO w");
        assertEquals("Duplicate primary key: 40", refusal("INSERT INTO t VALUES (9, 40)"));
        assertEquals("1:10,1:30,2:20,2:40",
            first("SELECT LISTAGG(id || ':' || w, ',') WITHIN GROUP (ORDER BY id, w) FROM t"));
    }

    @Test
    public void aRowThatKeepsAKeySharedBeforeItWasEnforcedMayBeUpdated() {
        start(true, true);
        engine.execute("CREATE TABLE t (id INT, v VARCHAR)");
        engine.execute("INSERT INTO t VALUES (1, 'a'), (1, 'b')");
        engine.execute("ALTER TABLE t ADD UNIQUE (id)");
        engine.execute("UPDATE t SET v = 'c' WHERE v = 'b'");
        assertEquals("1=a,1=c", first(ROWS));
        assertEquals("Duplicate unique key on column 'ID': 1", refusal("INSERT INTO t VALUES (1, 'd')"));
    }
}
