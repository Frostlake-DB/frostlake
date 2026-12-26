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

package dev.frostlake.rt.py;

/**
 * What a statement a Python handler issued came to: its result, or the engine's refusal as text. The refusal goes
 * back into Python as a value, never as a host exception: an exception thrown across into Python while another
 * language's frame lies below it on the thread (a JavaScript procedure's {@code snowflake.execute} calling the
 * procedure) failed on the polyglot runtime's own sharing check the second time it happened.
 */
public final class SnowparkOutcome {

    private final PythonResultSet result;

    private final String refusal;

    private final String queryId;

    private final Integer sqlErrorCode;

    private final String message;

    private final String rawMessage;

    private final String sqlState;

    private SnowparkOutcome(final PythonResultSet result, final String refusal, final String queryId,
        final Integer sqlErrorCode, final String message, final String rawMessage, final String sqlState) {
        this.result = result;
        this.refusal = refusal;
        this.queryId = queryId;
        this.sqlErrorCode = sqlErrorCode;
        this.message = message;
        this.rawMessage = rawMessage;
        this.sqlState = sqlState;
    }

    /**
     * @param result what the statement answered
     * @return the outcome of a statement that ran
     */
    static SnowparkOutcome of(final PythonResultSet result) {
        return new SnowparkOutcome(result, null, null, null, null, null, null);
    }

    /**
     * @param refusal the engine's refusal, as Python's {@code str()} of the exception reads it
     * @return the outcome of a statement the engine refused
     */
    static SnowparkOutcome refusedWith(final String refusal) {
        return new SnowparkOutcome(null, refusal, null, null, null, null, null);
    }

    /**
     * @param refusal the engine's refusal, as Snowpark's exception reads it
     * @param queryId the ID of the statement the engine ran and refused
     * @param sqlErrorCode the refusal's vendor code
     * @param message the refusal as the connector words it: its code in six digits, its SQLSTATE, its text
     * @param rawMessage the refusal's own text
     * @param sqlState the refusal's SQLSTATE
     * @return the outcome of a statement the engine ran and refused
     */
    static SnowparkOutcome refusedWith(final String refusal, final String queryId, final int sqlErrorCode,
        final String message, final String rawMessage, final String sqlState) {
        return new SnowparkOutcome(null, refusal, queryId, Integer.valueOf(sqlErrorCode), message, rawMessage,
            sqlState);
    }

    /** @return whether the engine refused the statement */
    public boolean refused() {
        return refusal != null;
    }

    /** @return the engine's refusal, or null when the statement ran */
    public String refusal() {
        return refusal;
    }

    /** @return the ID of the statement the engine ran and refused, or null for any other outcome */
    public String queryId() {
        return queryId;
    }

    /** @return the vendor code of the refusal of a statement the engine ran, or null for any other outcome */
    public Integer sqlErrorCode() {
        return sqlErrorCode;
    }

    /**
     * @return the refusal of a statement the engine ran, as the connector words it ({@code 100051 (22012): Division by
     *     zero}), or null for any other outcome
     */
    public String message() {
        return message;
    }

    /** @return the own text of the refusal of a statement the engine ran, or null for any other outcome */
    public String rawMessage() {
        return rawMessage;
    }

    /** @return the SQLSTATE of the refusal of a statement the engine ran, or null for any other outcome */
    public String sqlState() {
        return sqlState;
    }

    /** @return what the statement answered, or null when it was refused */
    public PythonResultSet result() {
        return result;
    }
}
