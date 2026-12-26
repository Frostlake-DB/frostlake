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
 * A request found its pipe other than the one its rows were read for: the pipe was replaced, its table's columns
 * changed, or another role reads it otherwise, between the request before and this one. Nothing of the request
 * has run; it reads its rows again for the pipe as it is now, and runs.
 */
public final class StreamingPipeMoved extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final transient StreamingPipe found;

    /**
     * @param found the pipe as the request found it
     */
    public StreamingPipeMoved(final StreamingPipe found) {
        super("The pipe changed since it was last read");
        this.found = found;
    }

    /** The pipe as the request found it. */
    public StreamingPipe found() {
        return found;
    }
}
