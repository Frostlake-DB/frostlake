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

package dev.frostlake.security;

/** A role or a user renamed while sessions that act with it are open (see SessionContext#renameRole). */
final class PrincipalRename {

    private final boolean user;
    private final String from;
    private final String to;

    PrincipalRename(final boolean user, final String from, final String to) {
        this.user = user;
        this.from = from;
        this.to = to;
    }

    /** Whether a user was renamed; a role otherwise. */
    boolean isUser() {
        return user;
    }

    /** The name before, as the catalog kept it. */
    String getFrom() {
        return from;
    }

    /** The name after. */
    String getTo() {
        return to;
    }
}
