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

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The parameters a session set that a query's values may follow - a time zone, an output format - as one text: a
 * dynamic table refreshed by the change of its input keeps the rows an earlier refresh computed, so the refresh
 * runs under the parameters that one ran under or reads the query whole. What only a client or the handling of a
 * statement reads is left out.
 */
final class RefreshSessionParameters {

    private static final Set<String> NOT_READ = Set.of("QUERY_TAG", "MULTI_STATEMENT_COUNT", "AUTOCOMMIT",
        "STATEMENT_TIMEOUT_IN_SECONDS", "STATEMENT_QUEUED_TIMEOUT_IN_SECONDS", "LOCK_TIMEOUT", "ABORT_DETACHED_QUERY",
        "USE_CACHED_RESULT", "ROWS_PER_RESULTSET", "TRACE_LEVEL", "LOG_LEVEL", "TRANSACTION_ABORT_ON_ERROR");
    private static final String[] CLIENT_PREFIXES = {"CLIENT_", "JDBC_", "ODBC_", "GO_", "PYTHON_", "DOTNET_",
        "NODE_", "JS_"};

    private RefreshSessionParameters() {
    }

    /**
     * The parameters as one text.
     *
     * @param set the parameters the session set, by name
     * @return each parameter a query's values may follow with its value, in the order of their names
     */
    static String of(final Map<String, Object> set) {
        final Map<String, Object> read = new TreeMap<>();
        for (final Map.Entry<String, Object> parameter : set.entrySet()) {
            final String name = parameter.getKey().toUpperCase(Locale.ROOT);
            boolean client = NOT_READ.contains(name);
            for (final String prefix : CLIENT_PREFIXES) {
                client = client || name.startsWith(prefix);
            }
            if (!client) {
                read.put(name, parameter.getValue());
            }
        }
        return read.toString();
    }
}
