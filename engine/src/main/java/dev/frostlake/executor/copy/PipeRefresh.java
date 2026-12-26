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

package dev.frostlake.executor.copy;

import java.time.Instant;

/** The files an {@code ALTER PIPE … REFRESH [PREFIX = …] [MODIFIED_AFTER = …]} loads; either filter may be absent. */
final class PipeRefresh {

    private final String prefix;
    private final Instant modifiedAfter;

    PipeRefresh(final String prefix, final Instant modifiedAfter) {
        this.prefix = prefix;
        this.modifiedAfter = modifiedAfter;
    }

    /** What the names of the files loaded start with, below the pipe's location, or null for any. */
    String prefix() {
        return prefix;
    }

    /** The instant the files loaded were modified after, or null for any. */
    Instant modifiedAfter() {
        return modifiedAfter;
    }
}
