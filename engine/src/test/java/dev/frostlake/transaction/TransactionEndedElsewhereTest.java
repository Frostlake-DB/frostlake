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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A thread whose transaction another thread ended is in none, asked between two statements too. */
public class TransactionEndedElsewhereTest {

    @Test
    public void aTransactionAnotherThreadCommittedIsNotActiveHere() throws InterruptedException {
        final DatabaseEngine engine = new DatabaseEngine();
        try {
            engine.execute("CREATE DATABASE d");
            engine.execute("CREATE TABLE d.public.t (a INT)");
            final TransactionManager transactions = engine.getTransactionManager();
            assertFalse(transactions.hasActiveTransaction());
            engine.execute("BEGIN");
            engine.execute("INSERT INTO d.public.t VALUES (1)");
            assertTrue(transactions.hasActiveTransaction());
            final Long id = transactions.getCurrentTransactionId();
            final Thread other = new Thread(new Runnable() {
                @Override
                public void run() {
                    transactions.setCurrentTransaction(id);
                    engine.execute("COMMIT");
                }
            });
            other.start();
            other.join();
            assertFalse(transactions.hasActiveTransaction(), "the transaction is over");
            assertEquals("[1]", String.valueOf(
                engine.executeQuery("SELECT COUNT(*) FROM d.public.t").getRows().get(0).getValues()));
        } finally {
            engine.shutdown();
        }
    }
}
