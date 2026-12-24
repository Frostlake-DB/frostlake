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
 * A streaming request that is answered with an error: the HTTP status, the stable code and the sentence of the
 * {@code {"code": ..., "message": ...}} body every Snowpipe Streaming endpoint answers a failure with.
 */
public final class StreamingRefusal extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** The code of a continuation token whose channel was opened again since it was issued (documented). */
    public static final String STALE_TOKEN = "STALE_CONTINUATION_TOKEN_SEQUENCER";
    /** The sentence that goes with {@link #STALE_TOKEN} (documented). */
    public static final String STALE_TOKEN_MESSAGE =
        "Channel sequencer in the continuation token is stale. Please reopen the channel";
    /** The code of a continuation token that is not the one the channel's last answer issued. */
    public static final String ROW_SEQUENCER = "ERR_CHANNEL_HAS_INVALID_ROW_SEQUENCER";
    /** The code of a pipe that is not there, or that the role may not use (documented as a channel status). */
    public static final String NO_PIPE = "ERR_PIPE_DOES_NOT_EXIST_OR_NOT_AUTHORIZED";
    /** The code of a target table that is not there, or that the role may not write (documented likewise). */
    public static final String NO_TABLE = "ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED";
    /** The code of a channel nobody opened, or that was dropped. */
    public static final String NO_CHANNEL = "ERR_CHANNEL_DOES_NOT_EXIST_OR_IS_NOT_AUTHORIZED";
    /** The code of a request the endpoint cannot read. */
    public static final String BAD_REQUEST = "ERR_INVALID_REQUEST";

    private final int status;
    private final String code;

    /**
     * @param status  the HTTP status
     * @param code    the stable code
     * @param message the sentence
     */
    public StreamingRefusal(final int status, final String code, final String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    /**
     * A request the endpoint cannot read.
     *
     * @param message what is wrong with it
     * @return the refusal, a 400
     */
    public static StreamingRefusal badRequest(final String message) {
        return new StreamingRefusal(400, BAD_REQUEST, message);
    }

    /** The HTTP status the request is answered with. */
    public int status() {
        return status;
    }

    /** The stable code of the answer's body. */
    public String code() {
        return code;
    }
}
