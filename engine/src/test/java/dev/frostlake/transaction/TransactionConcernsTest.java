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
package dev.frostlake.transaction;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.metastore.QualifiedName;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a transaction answers another session's statement about the tables it holds: a statement that moves or
 * reshapes a table follows it only in the transactions that hold it, and looks at nothing of the others, which may
 * be writing their own changes at that moment.
 */
public class TransactionConcernsTest {

    private DatabaseEngine engine;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        engine.execute("CREATE DATABASE d");
        engine.execute("USE d.PUBLIC");
        engine.execute("CREATE TABLE t (k INT)");
        engine.execute("CREATE TABLE u (k INT)");
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private Transaction open() {
        return engine.getTransactionManager().getActiveTransactions().iterator().next();
    }

    private long count(final String table) {
        return ((Number) engine.execute("SELECT COUNT(*) FROM " + table).getResultSets().get(0).getRows().get(0)
            .getValues().get(0)).longValue();
    }

    @Test
    public void aTransactionHoldsTheTablesItWroteAndNoOther() {
        engine.execute("BEGIN TRANSACTION");
        engine.execute("INSERT INTO t VALUES (1)");
        assertTrue(open().concerns(QualifiedName.key("D", "PUBLIC", "T")));
        assertFalse(open().concerns(QualifiedName.key("D", "PUBLIC", "U")));
        engine.execute("ROLLBACK");
    }

    @Test
    public void aTransactionThatOnlyDeletedNothingStillHoldsItsTable() {
        engine.execute("BEGIN TRANSACTION");
        engine.execute("DELETE FROM u WHERE k = 7");
        assertTrue(open().concerns(QualifiedName.key("D", "PUBLIC", "U")), "it holds the table's lock");
        engine.execute("ROLLBACK");
    }

    @Test
    public void aRenamedTableIsFollowedAndHeldUnderItsNewName() {
        engine.execute("BEGIN TRANSACTION");
        engine.execute("INSERT INTO t VALUES (1), (2)");
        final Transaction held = open();
        engine.getTransactionManager().tablesMoved(java.util.Collections.singletonMap(
            QualifiedName.key("D", "PUBLIC", "T"), QualifiedName.key("D", "PUBLIC", "T2")));
        assertTrue(held.concerns(QualifiedName.key("D", "PUBLIC", "T2")));
        assertTrue(held.hasWritten(QualifiedName.key("D", "PUBLIC", "T2")));
        engine.execute("ROLLBACK");
        assertEquals(0L, count("t"));
    }
}
