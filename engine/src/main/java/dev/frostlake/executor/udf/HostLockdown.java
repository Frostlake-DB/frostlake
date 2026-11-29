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

package dev.frostlake.executor.udf;

import dev.frostlake.config.EngineConfig;
import dev.frostlake.metastore.model.UdfLanguage;

/**
 * What an engine under {@code host.lockdown} refuses to do for a statement. A Java, Scala or Python handler runs
 * with the server's own reach of its host - its files, its network, its processes - and a PUT or a GET reads and
 * writes the server's file system, so whoever may issue such a statement acts as the server's operating-system
 * user. An engine locked down refuses them: the handler where it is created and again where it would be compiled,
 * loaded or run, so that one a catalog already holds stays unrun. SQL and JavaScript bodies are untouched, a
 * JavaScript handler having no way to the host.
 */
public final class HostLockdown {

    private HostLockdown() {
    }

    /** Whether the engine running a statement on this thread is locked down. */
    public static boolean isOn() {
        final EngineConfig config = RunningEngine.config();
        return config != null && config.isHostLockdown();
    }

    /** Whether a handler in this language reaches the host. */
    public static boolean reachesHost(final UdfLanguage language) {
        return language == UdfLanguage.JAVA || language == UdfLanguage.SCALA || language == UdfLanguage.PYTHON;
    }

    /** Refuses a handler in this language where the running engine is locked down. */
    public static void requireMayRun(final UdfLanguage language) {
        if (reachesHost(language) && isOn()) {
            throw new RuntimeException("LANGUAGE " + language.name() + " handlers are refused on this server: "
                + EngineConfig.PROP_HOST_LOCKDOWN + " is on, and such a handler runs with the server's own access"
                + " to its host.");
        }
    }

    /**
     * Refuses a PUT or a GET where the engine it is issued to is locked down.
     *
     * @param config  that engine's configuration
     * @param command PUT or GET, for the refusal
     */
    public static void requireMayTransfer(final EngineConfig config, final String command) {
        if (config.isHostLockdown()) {
            throw new RuntimeException(command + " is refused on this server: " + EngineConfig.PROP_HOST_LOCKDOWN
                + " is on, and " + command + " reads and writes the server's own file system.");
        }
    }
}
