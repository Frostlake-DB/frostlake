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

/**
 * The refusal of a routine named under a database's INFORMATION_SCHEMA when that database is not there: {@code
 * Object 'NOSUCH' does not exist or not authorized.}, the database spelled as its name reads, unquoted. It carries
 * error 2001 with SQLSTATE 02000, where the same sentence raised for a missing table carries 2003 / 42S02, and it
 * is raised whatever the routine's name — a built-in, a table function called as a scalar one or no function at
 * all — before a row is read (live-verified).
 */
public class MissingQualifierDatabase extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** The error code a handler's SQLCODE and a client's driver read. */
    public static final int CODE = 2001;

    /** The SQLSTATE a handler and a client's driver read. */
    public static final String STATE = "02000";

    /**
     * @param database the missing database's canonical name
     */
    public MissingQualifierDatabase(final String database) {
        super(SqlCompilationError.of("Object '" + database + "' does not exist or not authorized."));
    }
}
