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

package dev.frostlake.rt.py;

import java.util.Map;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Value;

/**
 * An interpreter no statement runs on, with what a thread binds to run one on it: the runtime's own module and
 * the helper modules made on it so far (see {@link PythonRuntime}).
 */
final class PooledInterpreter {

    private final Context context;
    private final Value runtime;
    private final Map<String, Value> modules;

    PooledInterpreter(final Context context, final Value runtime, final Map<String, Value> modules) {
        this.context = context;
        this.runtime = runtime;
        this.modules = modules;
    }

    Context context() {
        return context;
    }

    Value runtime() {
        return runtime;
    }

    Map<String, Value> modules() {
        return modules;
    }
}
