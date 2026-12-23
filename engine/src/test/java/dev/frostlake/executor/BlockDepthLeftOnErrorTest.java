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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A thread's count of running blocks comes back to what it was when a block is left, the blocks inside it that an
 * Error kept from being left - the stack ran out while it unwound - left with it. A count that stayed raised would
 * make every later statement of the thread a block's statement: none would start its own clock, zone or cancel.
 *
 * <p>Engine internals are asked, so the class is embedded-only.
 */
public class BlockDepthLeftOnErrorTest {

    private DatabaseEngine engine;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        engine.execute("CREATE DATABASE d");
        engine.execute("USE d.PUBLIC");
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    @Test
    public void blocksThatWereNeverLeftAreLeftWithTheOneAroundThem() {
        final ProceduralExecutor blocks = engine.getExecutor().getProceduralExecutor();
        final int enclosing = blocks.getBlockDepth();
        blocks.enterBlock();
        // Two blocks inside, whose own leaving never ran.
        blocks.enterBlock();
        blocks.enterBlock();
        assertEquals(enclosing + 3, blocks.getBlockDepth());
        blocks.exitBlockTo(enclosing);
        assertEquals(enclosing, blocks.getBlockDepth());
        assertFalse(blocks.isExecutingBlock());
    }

    @Test
    public void aBlockThatWasNeverEnteredLeavesTheDepthAlone() {
        final ProceduralExecutor blocks = engine.getExecutor().getProceduralExecutor();
        blocks.enterBlock();
        blocks.exitBlockTo(1);
        assertEquals(1, blocks.getBlockDepth());
        assertTrue(blocks.isExecutingBlock());
        blocks.exitBlockTo(0);
        assertEquals(0, blocks.getBlockDepth());
    }

    @Test
    public void anErrorOutOfNestedBlocksLeavesNoneRunning() {
        engine.execute("""
            CREATE FUNCTION overflow() RETURNS INT LANGUAGE JAVA HANDLER = 'O.f' AS
            $$ class O { public static int f() { throw new StackOverflowError(); } } $$""");
        engine.execute("""
            CREATE PROCEDURE deep() RETURNS INT AS
            BEGIN
              BEGIN
                BEGIN TRANSACTION;
                BEGIN
                  LET x := (SELECT overflow());
                  RETURN x;
                END;
              END;
            END""");
        assertThrows(Throwable.class, new Executable() {
            @Override
            public void execute() {
                engine.execute("BEGIN CALL deep(); RETURN 1; END");
            }
        });
        assertEquals(0, engine.getExecutor().getProceduralExecutor().getBlockDepth());
        assertEquals(0, engine.getTransactionManager().scopeDepth());
        assertFalse(engine.getTransactionManager().hasActiveTransaction());
        // The next statement of the thread is its own outermost one: a block runs, and to the depth bodies run to.
        assertEquals("2", String.valueOf(engine.executeQuery("BEGIN LET y := 1; RETURN y + 1; END")
            .getRows().get(0).getValue(0)));
    }
}
