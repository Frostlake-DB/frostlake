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

package dev.frostlake.persistence;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** When a checkpoint pays: by what the log holds and what its statements took, against the last checkpoint's size. */
public class CheckpointRuleTest {

    private static final long MB = 1024L * 1024;
    private static final long SECOND = 1_000_000_000L;

    @Test
    public void aSmallDatabaseWaitsForTheLeastLog() {
        final CheckpointRule rule = new CheckpointRule();
        assertFalse(rule.due(0));
        assertFalse(rule.due(64 * MB - 1));
        assertTrue(rule.due(64 * MB));
        rule.checkpointed(5 * MB);
        assertFalse(rule.due(64 * MB - 1));
        assertTrue(rule.due(64 * MB));
    }

    @Test
    public void aLargeOneWaitsForHalfItsLastCheckpoint() {
        final CheckpointRule rule = new CheckpointRule();
        rule.checkpointed(1000 * MB);
        assertFalse(rule.due(500 * MB - 1));
        assertTrue(rule.due(500 * MB));
    }

    @Test
    public void theWorkOfShortStatementsCountsWhereTheLogStaysShort() {
        final CheckpointRule rule = new CheckpointRule();
        rule.worked(10 * SECOND - 1);
        assertFalse(rule.due(1));
        rule.worked(1);
        assertTrue(rule.due(1));
        // 1,000,000,000 bytes take ten seconds to write, and the work may reach five times that.
        rule.checkpointed(1_000_000_000L);
        assertFalse(rule.due(1), "a checkpoint starts the count again");
        rule.worked(50 * SECOND - 1);
        assertFalse(rule.due(1));
        rule.worked(1);
        assertTrue(rule.due(1));
    }

    @Test
    public void aFailedCheckpointIsTriedAgainOnceAsMuchHasGathered() {
        final CheckpointRule rule = new CheckpointRule();
        rule.worked(11 * SECOND);
        assertTrue(rule.due(70 * MB));
        rule.failed(70 * MB);
        assertFalse(rule.due(70 * MB));
        assertFalse(rule.due(134 * MB - 1));
        assertTrue(rule.due(134 * MB));
        rule.worked(10 * SECOND);
        assertTrue(rule.due(70 * MB));
    }

    @Test
    public void aShutdownWritesOneWhereReplayingWouldTakeLonger() {
        final CheckpointRule rule = new CheckpointRule();
        assertFalse(rule.paysAtShutdown(0), "nothing was logged");
        assertTrue(rule.paysAtShutdown(1), "there is no checkpoint yet");
        rule.checkpointed(1000 * MB);
        assertFalse(rule.paysAtShutdown(100 * MB));
        assertTrue(rule.paysAtShutdown(100 * MB + 1));
        // 1,000 MB take 10.5 seconds to write.
        rule.worked(10 * SECOND);
        assertFalse(rule.paysAtShutdown(1));
        rule.worked(SECOND);
        assertTrue(rule.paysAtShutdown(1));
        assertFalse(rule.paysAtShutdown(0));
    }
}
