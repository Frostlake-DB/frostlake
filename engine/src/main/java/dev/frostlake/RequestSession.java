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

import dev.frostlake.security.SessionSettings;

/**
 * What the engine's front end asks of the session a request runs in, to decide what the request holds of the engine
 * while it runs (see {@link EngineAccess}): a session over HTTP and an in-process connection answer alike.
 */
public interface RequestSession {

    /**
     * @return whether the session commits each statement as it ends
     */
    boolean isAutoCommit();

    /**
     * @return whether the session has a transaction open
     */
    boolean isInTransaction();

    /**
     * @return the session's open transaction, or null
     */
    Long getTransactionId();

    /**
     * @return the session's parameters and variables
     */
    SessionSettings getSettings();

    /**
     * @return the session's current database, or null
     */
    String getCurrentDatabase();

    /**
     * @return the session's current schema, or null
     */
    String getCurrentSchema();
}
