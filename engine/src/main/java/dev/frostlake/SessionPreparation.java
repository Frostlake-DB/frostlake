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

/**
 * What a request does in its session once it holds the engine, before its statement runs: the statements a client of
 * the engine would otherwise send ahead of it, each waiting for the engine on its own - a sign-in, a role, a look at
 * the catalog, the schema the statement's names are read in. Done under what the request's statement holds, so
 * nothing it found changes before the statement runs, and the request waits for the engine once (see
 * {@link ConcurrentDatabaseEngine}).
 */
public interface SessionPreparation {

    /**
     * Prepares the session.
     *
     * @param session the session, bound to the calling thread, which holds the engine
     * @return false where the request's statement must not run: the request then ends having run none
     */
    boolean prepare(PreparingSession session);
}
