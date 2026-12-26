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

import java.io.IOException;

/**
 * A write-ahead log that a later version of the engine wrote, or used: this one does not know all it holds, so it is
 * neither replayed in part nor cut, and nothing of it was changed. The message names the versions and what to do.
 */
public final class LaterLogException extends IOException {

    private static final long serialVersionUID = 1L;

    /**
     * @param message which version wrote the log, which one this is, and what to do
     */
    public LaterLogException(final String message) {
        super(message);
    }
}
