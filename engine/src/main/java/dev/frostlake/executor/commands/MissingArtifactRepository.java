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

package dev.frostlake.executor.commands;

import dev.frostlake.executor.SqlCompilationError;

/**
 * The refusal of a Python routine's ARTIFACT_REPOSITORY that is not there. It carries error 2001 with SQLSTATE 02000,
 * where the same sentence of a missing table carries 2003 with 42S02 (live-verified).
 */
final class MissingArtifactRepository extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** The error code a handler's SQLCODE and a client's driver read. */
    static final int CODE = 2001;

    /** The SQLSTATE a handler and a client's driver read. */
    static final String STATE = "02000";

    /**
     * @param written the repository's name as written
     */
    MissingArtifactRepository(final String written) {
        super(SqlCompilationError.of("Object '" + written + "' does not exist or not authorized."));
    }
}
