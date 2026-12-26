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
import dev.frostlake.executor.CallDepth;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A thread's count of running transaction scopes - blocks and procedure bodies - comes back to what it was when a
 * scope is left, whatever leaving it raises: an Error out of the rollback of a transaction the scope left open, and
 * an Error that kept the scopes inside it from being left at all, as when the stack runs out while it unwinds. A
 * count that stayed raised would be every later body's on the thread, and past the depth bodies run to each of them
 * would be refused.
 *
 * <p>The Error is raised by a transaction manager of the test's own, so the class is embedded-only.
 */
public class ScopeLeftOnErrorTest {

    private DatabaseEngine engine;
    private boolean rollbackOverflows;
    private TransactionManager transactions;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        rollbackOverflows = false;
        transactions = new TransactionManager(engine.getCatalog(), engine.getStorageEngine()) {
            @Override
            public void rollback() {
                if (rollbackOverflows) {
                    throw new StackOverflowError();
                }
                super.rollback();
            }
        };
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    @Test
    public void aScopeIsLeftWhenRollingItsTransactionBackRaisesAnError() {
        transactions.enterScope();
        final int level = transactions.scopeDepth();
        transactions.beginExplicitTransaction(null);
        rollbackOverflows = true;
        assertThrows(StackOverflowError.class, new Executable() {
            @Override
            public void execute() {
                transactions.exitScope(level);
            }
        });
        assertEquals(0, transactions.scopeDepth());
    }

    @Test
    public void theSameHoldsForTheExitThatCountsFromTheThreadsDepth() {
        transactions.enterScope();
        transactions.beginExplicitTransaction(null);
        rollbackOverflows = true;
        assertThrows(StackOverflowError.class, new Executable() {
            @Override
            public void execute() {
                transactions.exitScope();
            }
        });
        assertEquals(0, transactions.scopeDepth());
    }

    @Test
    public void scopesThatWereNeverLeftAreLeftWithTheOneAroundThem() {
        transactions.enterScope();
        final int level = transactions.scopeDepth();
        // Two scopes inside, whose own leaving never ran.
        transactions.enterScope();
        transactions.enterScope();
        assertEquals(3, transactions.scopeDepth());
        assertFalse(transactions.exitScope(level));
        assertEquals(0, transactions.scopeDepth());
    }

    @Test
    public void aTransactionOfTheScopeIsRolledBackAlthoughScopesInsideWereNeverLeft() {
        transactions.enterScope();
        final int level = transactions.scopeDepth();
        transactions.beginExplicitTransaction(null);
        transactions.enterScope();
        transactions.enterScope();
        assertTrue(transactions.exitScope(level));
        assertFalse(transactions.hasActiveTransaction());
        assertEquals(0, transactions.scopeDepth());
    }

    @Test
    public void aScopeThatWasNeverEnteredLeavesTheDepthAlone() {
        transactions.enterScope();
        assertFalse(transactions.exitScope(2));
        assertEquals(1, transactions.scopeDepth());
        assertFalse(transactions.exitScope(1));
        assertEquals(0, transactions.scopeDepth());
    }

    @Test
    public void aLevelToldBeforeTheScopeIsEnteredLeavesItWhetherOrNotItWasEntered() {
        // As a body's statement does: the level first, then the scope entered where leaving it is certain.
        final int level = transactions.scopeDepth() + 1;
        // An Error before the count rose: nothing to leave.
        assertFalse(transactions.exitScope(level));
        assertEquals(0, transactions.scopeDepth());
        // An Error once it rose: the scope is left.
        transactions.enterScope();
        assertEquals(level, transactions.scopeDepth());
        assertFalse(transactions.exitScope(level));
        assertEquals(0, transactions.scopeDepth());
        // And inside another scope, whose own level stands.
        transactions.enterScope();
        final int inner = transactions.scopeDepth() + 1;
        assertFalse(transactions.exitScope(inner));
        assertEquals(1, transactions.scopeDepth());
        transactions.enterScope();
        assertFalse(transactions.exitScope(inner));
        assertEquals(1, transactions.scopeDepth());
        assertFalse(transactions.exitScope(1));
        assertEquals(0, transactions.scopeDepth());
    }

    @Test
    public void bodiesRunToTheirDepthAgainAfterManyScopesFailedToLeave() {
        // Each round leaves the depth where it began, so the rounds never add up to the limit of bodies.
        for (int round = 0; round < CallDepth.LIMIT + 4; round++) {
            transactions.enterScope();
            final int level = transactions.scopeDepth();
            transactions.enterScope();
            transactions.exitScope(level);
        }
        assertEquals(0, transactions.scopeDepth());
    }
}
