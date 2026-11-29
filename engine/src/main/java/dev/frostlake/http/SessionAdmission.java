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

/**
 * Who a new session over HTTP is opened for. A server that asks for no sign-in opens one for any request, as the
 * engine's own user. One that does opens it for the user whose name and password the request's
 * {@code Authorization: Basic} header carries, and for nobody else.
 */
public final class SessionAdmission {

    /** What a request is told when it may open no session: the account's own sentence for a failed login. */
    public static final String REFUSAL = "Incorrect username or password was specified.";

    /** The code the account gives a failed login. */
    public static final String REFUSAL_CODE = "390100";
    /** What a login naming a disabled user is refused with, whatever its password (live-verified). */
    public static final String DISABLED = "User access disabled. Contact your local system administrator.";
    /** The account's code for that refusal. */
    public static final String DISABLED_CODE = "390101";

    /** What a refused request is asked for, in the {@code WWW-Authenticate} header. */
    public static final String CHALLENGE = "Basic realm=\"frostlake\", charset=\"UTF-8\"";

    private SessionAdmission() {
    }

    /**
     * Opens a session for a request.
     *
     * @param engine        the engine
     * @param authorization the request's {@code Authorization} header, or null
     * @param requestedId   the id the request asks the session to take, or null for one of the server's choosing
     * @return the session, or null where the server asks for a sign-in and the request carries none that holds
     */
    public static SessionContext open(final ConcurrentDatabaseEngine engine, final String authorization,
                                      final String requestedId) {
        final boolean named = requestedId != null && !requestedId.isEmpty();
        if (!engine.requiresSignIn()) {
            return named ? engine.getOrCreateSession(requestedId) : engine.createSession();
        }
        final BasicCredentials credentials = BasicCredentials.of(authorization);
        // The id is the server's own: one a client chose could be one another client guesses.
        if (credentials == null || named) {
            return null;
        }
        final SessionContext session = engine.createSession();
        if (!engine.signIn(session, credentials.getUser(), credentials.getPassword())) {
            engine.removeSession(session.getSessionId());
            return null;
        }
        return session;
    }
}
