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

/**
 * The refusals of a GRANT and of a REVOKE the session has no right to make: neither names the privilege that is
 * missing (live-verified).
 */
public final class GrantRefusal {

    private GrantRefusal() {
    }

    /**
     * A GRANT's refusal.
     *
     * @return {@code Grant not executed: Insufficient privileges.}
     */
    public static SecurityException notGranted() {
        return new SecurityException("Grant not executed: Insufficient privileges.");
    }

    /**
     * A REVOKE's refusal, which points at the grants of the one it would take from.
     *
     * @param holderKind the holder's kind in words, {@code ROLE}, {@code USER} or {@code DATABASE ROLE}
     * @param holderName the holder's name
     * @return {@code Revoke not executed: Insufficient privileges.} with its second line
     */
    public static SecurityException notRevoked(final String holderKind, final String holderName) {
        return new SecurityException("Revoke not executed: Insufficient privileges.\nSome requested grants were unchanged."
            + " If this result was unexpected, run 'SHOW GRANTS TO " + holderKind + " " + holderName + "' to review the"
            + " current grants and their grantors.");
    }
}
