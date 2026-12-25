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


package dev.frostlake.persistence;

import java.util.Map;

/**
 * What a file beside the write-ahead log holds of one refresh of a secondary database: the copy it applied, and the
 * identities the refresh gave what the copy brought, so that a restart gives them again.
 */
public final class AppliedRefresh {

    private final DatabaseCopy copy;
    private final Map<String, String> identities;

    AppliedRefresh(final DatabaseCopy copy, final Map<String, String> identities) {
        this.copy = copy;
        this.identities = identities;
    }

    /** The copy the refresh applied. */
    public DatabaseCopy copy() {
        return copy;
    }

    /** The identities the secondary's tables and tags took at the refresh, by the primary's. */
    public Map<String, String> identities() {
        return identities;
    }
}
