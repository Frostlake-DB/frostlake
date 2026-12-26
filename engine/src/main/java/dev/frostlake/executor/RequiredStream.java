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
package dev.frostlake.executor;

import dev.frostlake.metastore.model.Stream;

/**
 * A stream a statement read and found free of other sessions' transactions without taking it: an autocommit
 * statement that consumes the stream. Computed beside other sessions' statements, it looks for the stream again once
 * it holds the engine's data (see {@code QueryExecutor#claimWrittenTables}).
 */
final class RequiredStream {

    private final Stream stream;
    private final String resource;
    private final Long session;

    RequiredStream(final Stream stream, final String resource, final Long session) {
        this.stream = stream;
        this.resource = resource;
        this.session = session;
    }

    Stream getStream() {
        return stream;
    }

    /** The stream's full name, as a refusal and SHOW LOCKS name it. */
    String getResource() {
        return resource;
    }

    /** The number of the session the statement runs in, or null. */
    Long getSession() {
        return session;
    }
}
