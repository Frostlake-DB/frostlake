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
 * A statement of a streaming request that the engine refused: the engine's sentence and the SQLSTATE of its family.
 * A refusal of a value - a text that is no number, a NULL in a NOT NULL column - is a row's fault and is counted on
 * the channel; any other refuses the request.
 */
public final class StreamingStatementFailure extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String state;

    /**
     * @param message the engine's sentence
     * @param state   the SQLSTATE of the refusal, or null where it is of no known family
     * @param cause   what the statement failed with, or null
     */
    public StreamingStatementFailure(final String message, final String state, final Throwable cause) {
        super(message, cause);
        this.state = state;
    }

    /** The SQLSTATE of the refusal, or null. */
    public String state() {
        return state;
    }

    /**
     * Whether the statement failed on a row's value: a data exception (class 22) or a constraint the row breaks
     * (class 23).
     *
     * @return whether a row is at fault
     */
    public boolean isRowFault() {
        return state != null && (state.startsWith("22") || state.startsWith("23"));
    }

    /**
     * Whether the statement was refused for the role's privileges.
     *
     * @return whether the role may not run it
     */
    public boolean isUnauthorized() {
        return "42501".equals(state);
    }
}
