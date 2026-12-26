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
 */package dev.frostlake.task;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.ExclusiveEngineLock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The dynamic tables' sweep comes round every few seconds. It looks whether a table is due sharing the engine, and
 * takes the engine alone - which every session's statement waits for - only where one is.
 */
public class DynamicTableSweepLockTest {

    private DatabaseEngine engine;
    private int alone;
    private int shared;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        engine.execute("CREATE DATABASE d");
        engine.execute("USE d.PUBLIC");
        engine.execute("CREATE TABLE t (k INT)");
        engine.setExclusiveLock(new ExclusiveEngineLock() {
            @Override
            public boolean acquire() {
                alone++;
                return true;
            }

            @Override
            public void release() {
                // Nothing was taken.
            }

            @Override
            public boolean acquireShared() {
                shared++;
                return true;
            }

            @Override
            public void releaseShared() {
                // Nothing was taken.
            }

            @Override
            public boolean keepsStill() {
                return true;
            }

            @Override
            public boolean guardsCallers() {
                return false;
            }
        });
        alone = 0;
        shared = 0;
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    @Test
    public void aSweepThatFindsNothingDueSharesTheEngine() {
        engine.getTaskScheduler().sweepDynamicTables();
        assertEquals(1, shared);
        assertEquals(0, alone, "no table is due: no session's statement waits for the sweep");
    }

    @Test
    public void aTableWhoseLagHasNotPassedIsNotDue() {
        engine.execute("CREATE WAREHOUSE w");
        engine.execute("CREATE DYNAMIC TABLE later TARGET_LAG = '1 day' WAREHOUSE = w AS SELECT k FROM t");
        alone = 0;
        shared = 0;
        engine.getTaskScheduler().sweepDynamicTables();
        assertEquals(1, shared);
        assertEquals(0, alone);
    }
}
