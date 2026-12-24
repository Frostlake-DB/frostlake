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

/**
 * What an application does about a server that can no longer serve: one whose listener ended of an Error, an exhausted
 * heap most likely (see {@link DatabaseHttpServer#setFailureHandler}). The server has closed its ports by the time it
 * calls this, so no client is left waiting on it; the application decides what becomes of the process. The standalone
 * server ends it (see {@link ExitOnServerFailure}); a server inside an application calls nothing unless the
 * application sets a handler.
 */
public interface ServerFailureHandler {

    /**
     * Called once the server has closed its ports, on the thread that ended.
     *
     * @param server the server that stopped serving
     * @param cause  what ended its listener
     */
    void serverFailed(DatabaseHttpServer server, Throwable cause);
}
