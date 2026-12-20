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

import dev.frostlake.parser.FrostlakeParser;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One PUT's or GET's transfer of files between a driver and a stage, reached by an identifier that only the answer to
 * the statement gives away.
 */
final class StageTransfer {

    private final String id;
    private final String queryId;
    private final SessionContext session;
    private final FrostlakeParser.PutStatementContext put;
    private final String masterKey;
    private final Map<String, StageDownload> downloads;
    private final Map<String, StageUpload> uploads = new ConcurrentHashMap<String, StageUpload>();
    private volatile long usedAt = System.nanoTime();

    /**
     * @param id        the identifier
     * @param queryId   the query ID the statement runs under
     * @param session   the session the statement ran in
     * @param put       the PUT, or null for a GET
     * @param masterKey the key the files' own keys are encrypted under, in Base64, or null where the files travel as
     *                  they are
     * @param downloads the files a GET downloads, by the name the driver asks for
     */
    StageTransfer(final String id, final String queryId, final SessionContext session,
                  final FrostlakeParser.PutStatementContext put, final String masterKey,
                  final Map<String, StageDownload> downloads) {
        this.id = id;
        this.queryId = queryId;
        this.session = session;
        this.put = put;
        this.masterKey = masterKey;
        this.downloads = Collections.unmodifiableMap(new LinkedHashMap<String, StageDownload>(downloads));
    }

    String id() {
        return id;
    }

    String queryId() {
        return queryId;
    }

    SessionContext session() {
        return session;
    }

    FrostlakeParser.PutStatementContext put() {
        return put;
    }

    String masterKey() {
        return masterKey;
    }

    Map<String, StageDownload> downloads() {
        return downloads;
    }

    Map<String, StageUpload> uploads() {
        return uploads;
    }

    void used() {
        usedAt = System.nanoTime();
    }

    long usedAt() {
        return usedAt;
    }
}
