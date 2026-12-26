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

import dev.frostlake.ConcurrentDatabaseEngine;

import java.util.Locale;

/**
 * The format a Snowflake driver's session reads a query's rows in. Each client has a format parameter of its own and
 * reads no other's: a JDBC, Python, Go or ODBC session takes Arrow unless its parameter says JSON, a .NET session
 * takes JSON unless its parameter says ARROW, and any other client - the Node.js driver, which reads no Arrow, among
 * them - takes JSON whatever a parameter says (live-verified).
 */
final class SnowflakeClientFormat {

    private SnowflakeClientFormat() {
    }

    /**
     * Whether a session's query answers go back as Arrow.
     *
     * @param engine  the engine
     * @param session the session
     * @param client  the login's {@code CLIENT_APP_ID}, or null where none is known
     * @return true for Arrow, false for a JSON rowset
     */
    static boolean arrow(final ConcurrentDatabaseEngine engine, final SessionContext session, final String client) {
        final String parameter = parameterOf(client);
        if (parameter == null) {
            return false;
        }
        final Object format = engine.sessionParameter(session, parameter);
        if (format == null) {
            return !"DOTNET_QUERY_RESULT_FORMAT".equals(parameter);
        }
        return !"JSON".equals(format.toString().trim().toUpperCase(Locale.ROOT));
    }

    /** The format parameter a client reads, or null for a client that reads JSON alone. */
    private static String parameterOf(final String client) {
        if (client == null) {
            return null;
        }
        switch (client) {
            case "JDBC":
                return "JDBC_QUERY_RESULT_FORMAT";
            case "PythonConnector":
                return "PYTHON_CONNECTOR_QUERY_RESULT_FORMAT";
            case "Go":
                return "GO_QUERY_RESULT_FORMAT";
            case "ODBC":
                return "ODBC_QUERY_RESULT_FORMAT";
            case ".NET":
                return "DOTNET_QUERY_RESULT_FORMAT";
            default:
                return null;
        }
    }
}
