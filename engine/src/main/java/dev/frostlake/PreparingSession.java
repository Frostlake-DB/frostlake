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

import dev.frostlake.storage.ResultSet;

/**
 * A session as the request that prepares it reaches it while it holds the engine (see {@link SessionPreparation}).
 */
public interface PreparingSession {

    /**
     * Signs a user in to the session, as {@link ConcurrentDatabaseEngine#signIn} does for a request that holds
     * nothing.
     *
     * @param loginName the login name given
     * @param password  the password given
     * @return false where the name and the password stand for no user who may sign in
     */
    boolean signIn(String loginName, String password);

    /**
     * Runs a statement in the session that reads the catalog or changes the session alone - a SHOW, a DESCRIBE, a
     * USE - under what the request holds. It is no statement of the session's history and none the write-ahead log
     * keeps: it takes no query ID, and what it changes of the session is the session's from the request's own
     * statement on.
     *
     * @param sql the statement
     * @return its last result, or null where it answers none
     * @throws RuntimeException where the engine refuses it
     */
    ResultSet run(String sql);
}
