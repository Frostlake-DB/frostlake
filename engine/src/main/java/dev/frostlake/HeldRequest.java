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
package dev.frostlake;

import dev.frostlake.transaction.OptimisticReadGate;
import dev.frostlake.transaction.OptimisticWriteGate;
import dev.frostlake.transaction.ScriptedLocks;

/**
 * A request's own work, run once the request holds what it needs of the engine (see {@link EngineAccess#run}): its
 * session bound to the thread, its statements executed, its session's state taken back.
 */
public interface HeldRequest {

    /**
     * @param readOnly  whether the request shares the engine and only reads
     * @param computing how a statement that computes its changes sharing the engine takes its data alone, or null
     *                  for a request that does not
     * @param scripted  the holds of a request that runs its statements beside other sessions' requests, or null
     * @param reading   how a query that reads without holding the engine's data comes to hold it, or null
     * @return the request's result
     */
    ExecutionResult run(boolean readOnly, OptimisticWriteGate computing, ScriptedLocks scripted,
                        OptimisticReadGate reading);
}
