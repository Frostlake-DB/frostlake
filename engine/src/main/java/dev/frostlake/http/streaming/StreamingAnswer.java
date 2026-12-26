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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;

/** What a streaming request is answered with: a status, a media type and a body. */
public final class StreamingAnswer {

    private final int status;
    private final String contentType;
    private final byte[] body;

    private final String entityTag;

    private StreamingAnswer(final int status, final String contentType, final byte[] body) {
        this(status, contentType, body, null);
    }

    private StreamingAnswer(final int status, final String contentType, final byte[] body, final String entityTag) {
        this.status = status;
        this.contentType = contentType;
        this.body = body;
        this.entityTag = entityTag;
    }

    /**
     * The answer to a file written: no body, and the file's entity tag.
     *
     * @param entityTag the tag
     * @return the answer, a 200
     */
    public static StreamingAnswer stored(final String entityTag) {
        return new StreamingAnswer(200, "application/xml", new byte[0], entityTag);
    }

    /** The entity tag of a file written, or null for any other answer. */
    public String entityTag() {
        return entityTag;
    }

    /**
     * A JSON answer.
     *
     * @param body the body
     * @return the answer, a 200
     */
    public static StreamingAnswer json(final JsonNode body) {
        return new StreamingAnswer(200, "application/json", body.toString().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * A plain text answer.
     *
     * @param body the text
     * @return the answer, a 200
     */
    public static StreamingAnswer text(final String body) {
        return new StreamingAnswer(200, "text/plain; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * An error, in the shape every streaming endpoint answers one in: its stable code and its sentence.
     *
     * @param status  the HTTP status
     * @param code    the code
     * @param message the sentence
     * @return the answer
     */
    public static StreamingAnswer error(final int status, final String code, final String message) {
        final ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("code", code);
        body.put("message", message);
        return new StreamingAnswer(status, "application/json", body.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** The HTTP status. */
    public int status() {
        return status;
    }

    /** The body's media type. */
    public String contentType() {
        return contentType;
    }

    /** The body. */
    public byte[] body() {
        return body;
    }
}
