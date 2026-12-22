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
package dev.frostlake.jdbc;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLWarning;
import java.sql.Statement;

/**
 * The part of a statement the HTTP and the in-process drivers share, each call answered as the account's driver
 * answers it (live-verified):
 * <ul>
 *   <li>a closed statement refuses its calls with {@code Statement is closed.} (SQLSTATE 0A000, code 200024);</li>
 *   <li>the fetch size starts at 50 and keeps whatever it is given, the maximum row count and the query timeout
 *       keep a negative value too, and the widest field is 134217728;</li>
 *   <li>results are forward only, read only and closed at commit;</li>
 *   <li>a named cursor, a fetch direction other than forward, a maximum field size, pooling and closing on
 *       completion are features it does not have, refused with no message;</li>
 *   <li>an empty text is refused before it is sent: {@code Invalid SQL text: } (03000, 200021).</li>
 * </ul>
 */
public abstract class AbstractFrostlakeStatement implements Statement {

    /** The fetch size a statement starts with. */
    static final int DEFAULT_FETCH_SIZE = 50;

    /** The widest field a value holds, as the maximum field size answers it. */
    static final int MAX_FIELD_SIZE = 134217728;

    /** Whether the statement is closed. */
    protected boolean closed;

    /** The most rows a result hands out; 0 or less for all of them. */
    protected int maxRows;

    /** The query timeout in seconds, as set; 0 or less for none (see {@link #queryTimeout()}). */
    protected volatile int queryTimeoutSeconds;

    /** The fetch size, as set. */
    private int fetchSize = DEFAULT_FETCH_SIZE;

    /** Per-statement MULTI_STATEMENT_COUNT set via {@link #setParameter}, overriding the session's. */
    private Integer statementMultiCount;

    /**
     * The real driver's per-statement parameter surface ({@code unwrap(...).setParameter(...)});
     * MULTI_STATEMENT_COUNT is the one parameter this driver understands.
     *
     * @param name  the parameter's name
     * @param value its value
     * @throws SQLException for any other parameter
     */
    public void setParameter(final String name, final int value) throws SQLException {
        if (!"MULTI_STATEMENT_COUNT".equalsIgnoreCase(name)) {
            throw new SQLException("Unknown statement parameter: " + name);
        }
        this.statementMultiCount = Integer.valueOf(value);
    }

    /**
     * The multi-statement gate the real driver runs before executing (live-verified): the pack's
     * statement count must EQUAL the desired count — per-statement parameter first, else the
     * connection's session value — with 0 meaning any. An exact ALTER SESSION SET/UNSET
     * MULTI_STATEMENT_COUNT statement is gated like any other (under count 2 even the UNSET refuses as
     * 1 vs 2 — the per-statement parameter is the escape hatch); its assignment moves the connection's
     * value only once it passes.
     *
     * @param sql the request's text
     * @throws SQLException when the text holds another number of statements than asked for
     */
    protected final void applyMultiStatementGate(final String sql) throws SQLException {
        final int desired = desiredStatementCount();
        if (desired != 0) {
            final int actual = statementCount(sql);
            if (actual != desired) {
                throw JdbcMultiStatement.countMismatch(sql, actual, desired);
            }
        }
        final Integer assigned = JdbcMultiStatement.sessionCountAssignment(sql);
        if (assigned != null) {
            sessionStatementCount(assigned.intValue());
        }
    }

    /**
     * The statement count this request asks for: the statement's own parameter, else the session's.
     *
     * @return the count, 0 for any
     */
    protected final int desiredStatementCount() {
        return statementMultiCount != null ? statementMultiCount.intValue() : sessionStatementCount();
    }

    /**
     * The statement count the connection's session asks for.
     *
     * @return the count, 0 for any
     */
    protected abstract int sessionStatementCount();

    /**
     * Moves the statement count the connection's session asks for.
     *
     * @param count the new count
     */
    protected abstract void sessionStatementCount(int count);

    /**
     * The number of statements a text holds, as this transport counts them: by the parser where the text is
     * parsed in this process, by the lexer's tokens where it is handed to a server.
     *
     * @param sql the text
     * @return the count
     */
    protected abstract int statementCount(String sql);

    /**
     * Refuses a call on a closed statement.
     *
     * @throws SQLException when the statement is closed
     */
    protected void checkClosed() throws SQLException {
        if (closed) {
            throw closedStatement();
        }
    }

    /**
     * The refusal of a call on a closed statement.
     *
     * @return the refusal
     */
    static SQLException closedStatement() {
        return new SQLException("Statement is closed.", "0A000", 200024);
    }

    /**
     * Refuses a text with nothing in it, as the account's driver does before it sends one.
     *
     * @param sql the text
     * @throws SQLException when the text is empty
     */
    protected static void requireSqlText(final String sql) throws SQLException {
        if (sql == null) {
            throw new SQLException("Invalid SQL text: null", "03000", 200021);
        }
        if (sql.isEmpty()) {
            throw new SQLException("Invalid SQL text: " + sql, "03000", 200021);
        }
    }

    /**
     * The query timeout a statement runs under, in seconds: none for a timeout of zero or less.
     *
     * @return the timeout, 0 for none
     */
    protected int queryTimeout() {
        return Math.max(0, queryTimeoutSeconds);
    }

    @Override
    public int getMaxFieldSize() throws SQLException {
        checkClosed();
        return MAX_FIELD_SIZE;
    }

    @Override
    public void setMaxFieldSize(final int max) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public int getMaxRows() throws SQLException {
        checkClosed();
        return maxRows;
    }

    @Override
    public void setMaxRows(final int max) throws SQLException {
        checkClosed();
        this.maxRows = max;
    }

    @Override
    public void setEscapeProcessing(final boolean enable) throws SQLException {
        checkClosed();
    }

    @Override
    public int getQueryTimeout() throws SQLException {
        checkClosed();
        return queryTimeoutSeconds;
    }

    /** The statements this object runs are canceled once they run this long: "SQL execution canceled". */
    @Override
    public void setQueryTimeout(final int seconds) throws SQLException {
        checkClosed();
        queryTimeoutSeconds = seconds;
    }

    @Override
    public SQLWarning getWarnings() throws SQLException {
        checkClosed();
        return null;
    }

    @Override
    public void clearWarnings() throws SQLException {
        checkClosed();
    }

    @Override
    public void setCursorName(final String name) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setFetchDirection(final int direction) throws SQLException {
        if (direction != ResultSet.FETCH_FORWARD) {
            throw new SQLFeatureNotSupportedException();
        }
        checkClosed();
    }

    @Override
    public int getFetchDirection() throws SQLException {
        checkClosed();
        return ResultSet.FETCH_FORWARD;
    }

    @Override
    public void setFetchSize(final int rows) throws SQLException {
        checkClosed();
        this.fetchSize = rows;
    }

    @Override
    public int getFetchSize() throws SQLException {
        checkClosed();
        return fetchSize;
    }

    @Override
    public int getResultSetConcurrency() throws SQLException {
        checkClosed();
        return ResultSet.CONCUR_READ_ONLY;
    }

    @Override
    public int getResultSetType() throws SQLException {
        checkClosed();
        return ResultSet.TYPE_FORWARD_ONLY;
    }

    @Override
    public int getResultSetHoldability() throws SQLException {
        checkClosed();
        return ResultSet.CLOSE_CURSORS_AT_COMMIT;
    }

    @Override
    public boolean isClosed() throws SQLException {
        return closed;
    }

    @Override
    public void setPoolable(final boolean poolable) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public boolean isPoolable() throws SQLException {
        checkClosed();
        return false;
    }

    @Override
    public void closeOnCompletion() throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public boolean isCloseOnCompletion() throws SQLException {
        checkClosed();
        return false;
    }

    @Override
    public <T> T unwrap(final Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) {
            return iface.cast(this);
        }
        throw new SQLException(getClass().getName() + " not unwrappable from " + iface.getName());
    }

    @Override
    public boolean isWrapperFor(final Class<?> iface) throws SQLException {
        return iface.isInstance(this);
    }

    /**
     * The batch's update counts as longs, as the JDBC 4.2 API reads them: {@link #executeBatch()}'s counts, a failure
     * reported as it reports one.
     *
     * @return one count per statement of the batch
     * @throws SQLException as {@link #executeBatch()} throws
     */
    @Override
    public long[] executeLargeBatch() throws SQLException {
        final int[] counts = executeBatch();
        final long[] large = new long[counts.length];
        for (int i = 0; i < counts.length; i++) {
            large[i] = counts[i];
        }
        return large;
    }
}
