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
package dev.frostlake.replication;

import dev.frostlake.transaction.EngineLockRelease;
import dev.frostlake.transaction.ScriptedRequest;
import dev.frostlake.transaction.TableLockGate;

/** What a statement of one account gives up while it waits for another account. */
public final class EngineAside {

    private EngineAside() {
    }

    /**
     * What the statement the calling thread runs gives up to hold nothing of its engine, or null where it keeps
     * what it holds: inside a block or a procedure, inside an open transaction, and where it holds more than the
     * engine alone.
     *
     * @return what to release and to take again, or null
     */
    public static EngineLockRelease ofStatement() {
        if (ScriptedRequest.active()) {
            return null;
        }
        final EngineLockRelease release = TableLockGate.givenUpToWait();
        return release != null && release.givesAllUp() ? release : null;
    }
}
