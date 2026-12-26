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

package dev.frostlake.http.streaming;

/**
 * Who a streaming request runs as: the role its token asks for, and - where the server asks who a session is for -
 * the login name and the password the session is signed in to with.
 */
public final class StreamingGrant {

    private final String role;
    private final String login;
    private final String password;

    /**
     * @param role     the role asked for, as written, or null for the user's default
     * @param login    the login name, or null where the request gives none
     * @param password the password, or null
     */
    public StreamingGrant(final String role, final String login, final String password) {
        this.role = role;
        this.login = login;
        this.password = password;
    }

    /** The role asked for, as written, or null. */
    public String role() {
        return role;
    }

    /** The login name, or null. */
    public String login() {
        return login;
    }

    /** The password, or null. */
    public String password() {
        return password;
    }

    /**
     * The same user under another role.
     *
     * @param asked the role asked for, or null to keep this one's
     * @return the grant
     */
    public StreamingGrant withRole(final String asked) {
        return asked == null ? this : new StreamingGrant(asked, login, password);
    }
}
