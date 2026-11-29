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

package dev.frostlake.http.rest;

import java.util.concurrent.Future;

/**
 * An operation answered with {@code 202}: its future, when it was accepted, for expiry, and the user whose session
 * ran it where sessions are signed in to.
 */
final class RestPendingResult {

    private final Future<RestResponse> future;
    private final long acceptedAtMillis;
    private final String owner;

    RestPendingResult(final Future<RestResponse> future, final long acceptedAtMillis, final String owner) {
        this.future = future;
        this.acceptedAtMillis = acceptedAtMillis;
        this.owner = owner;
    }

    /** The user the result is answered to, or null where it is answered to whoever has its handle. */
    String owner() {
        return owner;
    }

    Future<RestResponse> future() {
        return future;
    }

    long acceptedAtMillis() {
        return acceptedAtMillis;
    }
}
