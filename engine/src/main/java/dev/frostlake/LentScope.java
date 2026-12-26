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

import dev.frostlake.executor.udf.HandlerCall;
import dev.frostlake.security.SessionSettings;

/**
 * What a thread running a session's statement has bound of that session - its current database, schema and
 * warehouse, its autocommit mode, its settings and with them its own temporary objects, its place in the query
 * history, its transaction - taken on that thread so that a thread it lends a statement to runs it in the same
 * session (see {@link DatabaseEngine#beginLentStatement(LentScope)}). An engine used with no session binds nothing,
 * and its scope is empty. It names the run of the stored procedure's handler the thread was in, which is what lends:
 * a scope taken outside one lends nothing.
 */
public final class LentScope {

    private final String[] catalogScope;
    private final boolean autoCommit;
    private final String historySession;
    private final SessionSettings settings;
    private final Long transactionId;
    private final boolean waitsForLocks;
    private final HandlerCall lender;

    LentScope(final String[] catalogScope, final boolean autoCommit, final String historySession,
              final SessionSettings settings, final Long transactionId, final boolean waitsForLocks,
              final HandlerCall lender) {
        this.catalogScope = catalogScope == null ? null : catalogScope.clone();
        this.autoCommit = autoCommit;
        this.historySession = historySession;
        this.settings = settings;
        this.transactionId = transactionId;
        this.waitsForLocks = waitsForLocks;
        this.lender = lender;
    }

    /** Whether the lending thread ran in a session: an engine used on its own binds none. */
    boolean ofSession() {
        return catalogScope != null || settings != null || historySession != null;
    }

    String[] catalogScope() {
        return catalogScope == null ? null : catalogScope.clone();
    }

    boolean autoCommit() {
        return autoCommit;
    }

    String historySession() {
        return historySession;
    }

    SessionSettings settings() {
        return settings;
    }

    Long transactionId() {
        return transactionId;
    }

    /** Whether the lending thread's own statements wait for a lock another session's transaction holds. */
    boolean waitsForLocks() {
        return waitsForLocks;
    }

    /** The handler's run the lending thread was in, or null for a thread that ran none. */
    HandlerCall lender() {
        return lender;
    }
}
