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

import dev.frostlake.DatabaseEngine;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A thread's counts of running blocks, of open variable scopes and of transaction scopes come back to what they
 * were when a block is left, whatever an Error makes of entering or leaving it: one raised as the outermost block of
 * a request is entered, with no block around it to put the counts right, and one that keeps a block's variable
 * scope from being left, the stack having run out as it unwound. A block count that stayed raised would make every
 * later statement of the thread a block's statement, and a scope that stayed open would show a later block the
 * names of a request that failed.
 *
 * <p>The Error is raised by an executor of the test's own, put in the place of the thread's, so the class is
 * embedded-only.
 */
public class BlockEnteringLeftOnErrorTest {

    private static final String NO_SUCH_NAME = "SQL compilation error: error line 1 at position 13\n"
        + "invalid identifier 'KEPT'";

    private DatabaseEngine engine;

    /** How many more blocks are entered before entering one raises an Error; negative for never. */
    private int blocksUntilEnteringFails = -1;

    /** How many more variable scopes are left before leaving one raises an Error; negative for never. */
    private int scopesUntilLeavingFails = -1;

    private ProceduralExecutor blocks;

    @BeforeEach
    public void setUp() throws Exception {
        engine = new DatabaseEngine();
        engine.execute("CREATE DATABASE d");
        engine.execute("USE d.PUBLIC");
        blocks = new ProceduralExecutor() {
            @Override
            public void enterBlock() {
                super.enterBlock();
                if (blocksUntilEnteringFails-- == 0) {
                    // The block counts as running, and nothing that leaves it has been reached yet.
                    throw new StackOverflowError();
                }
            }

            @Override
            public void exitScope() {
                if (scopesUntilLeavingFails-- == 0) {
                    throw new StackOverflowError();
                }
                super.exitScope();
            }
        };
        blocks.setQueryExecutor(engine.getExecutor());
        // The thread's blocks run on the test's executor, as a request's do on the one it is given back after a
        // wait for a table lock.
        final Field visitorField = QueryExecutor.class.getDeclaredField("visitor");
        visitorField.setAccessible(true);
        final SQLCommandVisitor visitor = (SQLCommandVisitor) visitorField.get(engine.getExecutor());
        visitor.resumeProceduralState(new SuspendedProceduralState(blocks, 0, null));
        assertEquals(blocks, engine.getExecutor().getProceduralExecutor());
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private String answer(final String sql) {
        try {
            return String.valueOf(engine.executeQuery(sql).getRows().get(0).getValue(0));
        } catch (final RuntimeException refused) {
            return refused.getMessage();
        }
    }

    private void assertNothingRuns() {
        assertEquals(0, blocks.getBlockDepth(), "blocks running");
        assertFalse(blocks.isExecutingBlock());
        assertEquals(0, blocks.scopeDepth(), "variable scopes open");
        assertEquals(0, engine.getTransactionManager().scopeDepth(), "transaction scopes open");
        assertFalse(engine.getTransactionManager().hasActiveTransaction());
    }

    @Test
    public void anErrorAsTheOutermostBlockIsEnteredLeavesNoBlockRunning() {
        blocksUntilEnteringFails = 0;
        assertThrows(Throwable.class, new Executable() {
            @Override
            public void execute() {
                engine.execute("BEGIN LET kept := 7; RETURN kept; END");
            }
        });
        assertNothingRuns();
        // The thread's next statement is its own outermost one, and a block runs.
        assertEquals("2", answer("BEGIN LET y := 1; RETURN y + 1; END"));
        assertNothingRuns();
    }

    @Test
    public void anErrorAsAProceduresBlockIsEnteredLeavesNoBlockRunning() {
        engine.execute("CREATE PROCEDURE p() RETURNS INT AS BEGIN LET kept := 7; RETURN kept; END");
        blocksUntilEnteringFails = 0;
        assertThrows(Throwable.class, new Executable() {
            @Override
            public void execute() {
                engine.execute("CALL p()");
            }
        });
        assertNothingRuns();
        assertEquals("7", answer("CALL p()"));
        assertNothingRuns();
    }

    @Test
    public void anErrorAsABlockInsideAnotherIsEnteredLeavesNoBlockRunning() {
        blocksUntilEnteringFails = 1;
        assertThrows(Throwable.class, new Executable() {
            @Override
            public void execute() {
                engine.execute("BEGIN LET kept := 7; BEGIN LET inner := 1; END; RETURN kept; END");
            }
        });
        assertNothingRuns();
        assertEquals(NO_SUCH_NAME, answer("BEGIN RETURN kept; END"));
    }

    @Test
    public void aScopeThatCouldNotBeLeftIsLeftWithTheBlockAroundIt() {
        // The inner block's scope is the first to be left, and leaving it fails.
        scopesUntilLeavingFails = 0;
        assertThrows(Throwable.class, new Executable() {
            @Override
            public void execute() {
                engine.execute("BEGIN LET kept := 7; BEGIN LET inner := 1; END; RETURN kept; END");
            }
        });
        assertNothingRuns();
        // No name of the request that failed is a later block's.
        assertEquals(NO_SUCH_NAME, answer("BEGIN RETURN kept; END"));
        assertEquals("2", answer("BEGIN LET y := 1; RETURN y + 1; END"));
        assertNothingRuns();
    }

    @Test
    public void theScopeOfTheOutermostBlockIsLeftAlthoughLeavingItFailedOnce() {
        scopesUntilLeavingFails = 0;
        assertThrows(Throwable.class, new Executable() {
            @Override
            public void execute() {
                engine.execute("BEGIN LET kept := 7; RETURN kept; END");
            }
        });
        assertNothingRuns();
        assertEquals(NO_SUCH_NAME, answer("BEGIN RETURN kept; END"));
    }

    @Test
    public void scopesThatWereNeverLeftAreLeftWithTheOneAroundThem() {
        final int enclosing = blocks.scopeDepth();
        blocks.enterBlockScope();
        blocks.setVariable("OUTER_NAME", Integer.valueOf(1));
        blocks.markDeclaredInCurrentScope("OUTER_NAME");
        // Two scopes inside, whose own leaving never ran.
        blocks.enterScope();
        blocks.enterBlockScope();
        blocks.setVariable("INNER_NAME", Integer.valueOf(2));
        blocks.markDeclaredInCurrentScope("INNER_NAME");
        assertEquals(enclosing + 3, blocks.scopeDepth());
        blocks.exitScopeTo(enclosing);
        assertEquals(enclosing, blocks.scopeDepth());
        assertFalse(blocks.hasVariable("OUTER_NAME"));
        assertFalse(blocks.hasVariable("INNER_NAME"));
        // A scope that was never entered leaves the depth alone.
        blocks.enterScope();
        blocks.exitScopeTo(enclosing + 1);
        assertEquals(enclosing + 1, blocks.scopeDepth());
        blocks.exitScopeTo(enclosing);
        assertEquals(enclosing, blocks.scopeDepth());
    }
}
