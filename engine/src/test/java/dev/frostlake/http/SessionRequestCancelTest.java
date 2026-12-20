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
package dev.frostlake.http;

import dev.frostlake.executor.StatementCancellation;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A cancel of a session ends the request that runs, not one that waits for it, whichever came or ended last. */
public class SessionRequestCancelTest {

    private final SessionContext session = new SessionContext();
    private final StatementCancellation first = began();
    private final StatementCancellation second = began();

    private static StatementCancellation began() {
        return new StatementCancellation(0);
    }

    @Test
    public void theRunningOneIsCanceledWhileAnotherWaits() {
        session.requestCame(first);
        session.requestRuns(first);
        session.requestCame(second);
        session.cancelRunning();
        assertTrue(first.isCanceled());
        assertFalse(second.isCanceled());
    }

    @Test
    public void oneThatRunsAfterAnotherEndedIsStillReached() {
        session.requestCame(first);
        session.requestRuns(first);
        session.requestCame(second);
        session.requestRuns(second);
        session.requestEnded(first);
        session.cancelRunning();
        assertTrue(second.isCanceled());
    }

    @Test
    public void oneThatWaitsForTheEngineIsReachedAndAnIdleSessionHasNone() {
        session.cancelRunning();
        session.requestCame(first);
        session.cancelRunning();
        assertTrue(first.isCanceled());
        session.requestEnded(first);
        session.requestCame(second);
        session.requestEnded(second);
        session.cancelRunning();
        assertFalse(second.isCanceled());
    }
}
