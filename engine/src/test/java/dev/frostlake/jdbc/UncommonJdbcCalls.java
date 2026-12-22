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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.sql.Blob;
import java.sql.CallableStatement;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Date;
import java.sql.NClob;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.Arrays;
import java.util.Calendar;
import java.util.HashMap;
import java.util.TimeZone;

/**
 * The calls of the driver few programs make, written once and run over the in-process driver
 * (UncommonJdbcCallsTest) and the HTTP driver (UncommonJdbcCallsHttpTest): a callable statement's OUT getters and
 * named binds, a prepared statement's stream, large-object and NULL binds, what a forward-only result set offers and
 * refuses, and the fixed answers of the database metadata.
 *
 * <p>A call is made by its name, so a refusal reads as one line: its class, its message, its SQLSTATE and its code.
 */
final class UncommonJdbcCalls {

    private static final String UNSUPPORTED = "THROWS SQLFeatureNotSupportedException: null | null | 0";
    private static final String NOT_UPDATABLE = "THROWS SQLException: ResultSet is not updatable | null | 0";

    private UncommonJdbcCalls() {
    }

    /**
     * What a call answers: its value as text, or its refusal.
     *
     * @param target the object called
     * @param api    the interface the method is declared by
     * @param name   the method
     * @param args   its arguments, none of them null
     * @return the value's text, {@code ok} for a call that answers nothing, or the refusal's line
     */
    static String answer(final Object target, final Class<?> api, final String name, final Object... args) {
        for (final Method method : api.getMethods()) {
            if (method.getName().equals(name) && takes(method.getParameterTypes(), args)) {
                return invoked(target, method, args);
            }
        }
        throw new IllegalArgumentException("no " + name + " of " + api.getName() + " takes " + Arrays.toString(args));
    }

    private static String invoked(final Object target, final Method method, final Object[] args) {
        try {
            final Object value = method.invoke(target, args);
            return method.getReturnType() == void.class ? "ok" : shown(value);
        } catch (final InvocationTargetException thrown) {
            final Throwable cause = thrown.getCause();
            if (cause instanceof SQLException) {
                final SQLException refusal = (SQLException) cause;
                return "THROWS " + cause.getClass().getSimpleName() + ": " + refusal.getMessage() + " | "
                    + refusal.getSQLState() + " | " + refusal.getErrorCode();
            }
            return "THROWS " + cause;
        } catch (final IllegalAccessException unreachable) {
            throw new IllegalStateException(unreachable);
        }
    }

    private static boolean takes(final Class<?>[] types, final Object[] args) {
        if (types.length != args.length) {
            return false;
        }
        for (int i = 0; i < types.length; i++) {
            if (!boxed(types[i]).isInstance(args[i])) {
                return false;
            }
        }
        return true;
    }

    private static Class<?> boxed(final Class<?> type) {
        if (type == int.class) {
            return Integer.class;
        }
        if (type == long.class) {
            return Long.class;
        }
        if (type == boolean.class) {
            return Boolean.class;
        }
        if (type == byte.class) {
            return Byte.class;
        }
        if (type == short.class) {
            return Short.class;
        }
        if (type == float.class) {
            return Float.class;
        }
        if (type == double.class) {
            return Double.class;
        }
        return type;
    }

    private static String shown(final Object value) {
        return value instanceof byte[] ? Arrays.toString((byte[]) value) : String.valueOf(value);
    }

    private static InputStream bytes(final String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    /** The first cell of a statement's answer, as the result set's getObject shows it. */
    private static String cell(final PreparedStatement statement) throws SQLException {
        try (ResultSet rs = statement.executeQuery()) {
            assertTrue(rs.next());
            return shown(rs.getObject(1));
        }
    }

    // ------------------------------------------------------------------ callable statement

    private static final String OUT_ROW = """
        SELECT 7 AS n, 'text' AS s, TRUE AS b, 1.5::FLOAT AS f, 12.345::NUMBER(10,3) AS dec, '2024-03-05'::DATE AS d,
               '10:20:30'::TIME AS t, '2024-03-05 10:20:30'::TIMESTAMP_NTZ AS ts, TO_BINARY('0102', 'HEX') AS bin,
               NULL::NUMBER AS nothing""";

    /**
     * An OUT getter reads its position of the first row of the statement's result, as the result set's getter of the
     * same name reads that column; a position that holds nothing reads as NULL does.
     *
     * @param c the connection
     */
    static void outGettersReadTheFirstRow(final Connection c) throws SQLException {
        final Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        try (CallableStatement call = c.prepareCall(OUT_ROW)) {
            assertEquals(0, call.getInt(1), "nothing was called yet");
            assertTrue(call.wasNull());
            assertNull(call.getString(1));
            assertNull(call.getObject(1));
            assertTrue(call.execute());
            assertEquals((byte) 7, call.getByte(1));
            assertFalse(call.wasNull());
            assertEquals((short) 7, call.getShort(1));
            assertEquals(7, call.getInt(1));
            assertEquals(7L, call.getLong(1));
            assertEquals(1.5f, call.getFloat(4));
            assertEquals(1.5d, call.getDouble(4));
            assertEquals(new BigDecimal("12.345"), call.getBigDecimal(5));
            assertEquals(new BigDecimal("12.3"), answerOfScale(call));
            assertEquals("text", call.getString(2));
            assertEquals("text", call.getNString(2));
            assertTrue(call.getBoolean(3));
            assertArrayEquals(new byte[] {1, 2}, call.getBytes(9));
            assertEquals(Long.valueOf(7L), call.getObject(1));
            assertEquals("text", call.getObject(2, new HashMap<String, Class<?>>()));
            assertEquals(Long.valueOf(7L), call.getObject(1, Long.class));
            assertEquals("text", call.getObject(2, String.class));
            try (ResultSet row = c.createStatement().executeQuery(OUT_ROW)) {
                assertTrue(row.next());
                assertEquals("2024-03-05", call.getString(6));
                assertEquals(row.getDate(6), call.getDate(6));
                assertEquals(row.getDate(6, utc), call.getDate(6, utc));
                assertEquals("10:20:30", call.getString(7));
                assertEquals(row.getTime(7), call.getTime(7));
                assertEquals(row.getTime(7, utc), call.getTime(7, utc));
                assertEquals(row.getTimestamp(8), call.getTimestamp(8));
                assertEquals(row.getTimestamp(8, utc), call.getTimestamp(8, utc));
                assertEquals(row.getObject(8), call.getObject(8));
            }

            assertEquals(0, call.getInt(10), "a NULL reads as the getter's zero");
            assertTrue(call.wasNull());
            assertNull(call.getString(10));
            assertNull(call.getBigDecimal(10));
            assertFalse(call.getBoolean(10));
            assertEquals(0L, call.getLong(10));
            assertEquals(0d, call.getDouble(10));
            assertNull(call.getDate(10));
            assertNull(call.getTime(10));
            assertNull(call.getTimestamp(10));
            assertNull(call.getBytes(10));
            assertNull(call.getObject(10));
            assertTrue(call.wasNull());
            assertEquals(7, call.getInt(1));
            assertFalse(call.wasNull());

            for (final int outside : new int[] {0, 11, -1}) {
                assertEquals(0, call.getInt(outside), "no value stands at " + outside);
                assertTrue(call.wasNull());
                assertNull(call.getString(outside));
                assertNull(call.getObject(outside));
                assertFalse(call.getBoolean(outside));
                assertNull(call.getBigDecimal(outside));
            }
            assertEquals("THROWS SQLException: Cannot convert value in the driver from type:12 to type:int, value=text."
                + " | 0A000 | 200038", answer(call, CallableStatement.class, "getInt", 2));
            for (final String name : new String[] {"getRef", "getBlob", "getClob", "getNClob", "getSQLXML", "getRowId",
                "getURL", "getCharacterStream", "getNCharacterStream"}) {
                assertEquals(UNSUPPORTED, answer(call, CallableStatement.class, name, 1), name);
                assertEquals(UNSUPPORTED, answer(call, CallableStatement.class, name, "n"), name);
            }
        }
    }

    @SuppressWarnings("deprecation")
    private static BigDecimal answerOfScale(final CallableStatement call) throws SQLException {
        return call.getBigDecimal(5, 1);
    }

    private static final String NAMED_ROW = """
        SELECT :n AS n, :s AS s, :b AS b, :f AS f, :dec AS dec, :d AS d, :t AS t, :ts AS ts, :bin AS bin,
               :nothing AS nothing""";

    /**
     * A named parameter binds, and reads, the position its name has among the statement's names, in any case of the
     * name; a name the statement does not have is refused.
     *
     * @param c the connection
     */
    static void namedParametersBindAndReadTheirPosition(final Connection c) throws SQLException {
        final Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        final Date day = Date.valueOf("2024-03-05");
        final Time time = new Time(37_230_000L);
        final Timestamp moment = new Timestamp(1_709_634_030_000L);
        try (CallableStatement named = c.prepareCall(NAMED_ROW);
             PreparedStatement numbered = c.prepareStatement(NAMED_ROW.replaceAll(":[a-z]+ AS", "? AS"))) {
            named.setInt("n", 7);
            named.setString("S", "text");
            named.setBoolean("b", true);
            named.setDouble("f", 1.5d);
            named.setBigDecimal("dec", new BigDecimal("12.345"));
            named.setDate("d", day);
            named.setTime("t", time);
            named.setTimestamp("ts", moment);
            named.setBytes("bin", new byte[] {1, 2});
            named.setNull("nothing", Types.INTEGER);
            numbered.setInt(1, 7);
            numbered.setString(2, "text");
            numbered.setBoolean(3, true);
            numbered.setDouble(4, 1.5d);
            numbered.setBigDecimal(5, new BigDecimal("12.345"));
            numbered.setDate(6, day);
            numbered.setTime(7, time);
            numbered.setTimestamp(8, moment);
            numbered.setBytes(9, new byte[] {1, 2});
            numbered.setNull(10, Types.INTEGER);
            assertTrue(named.execute());
            try (ResultSet row = numbered.executeQuery()) {
                assertTrue(row.next());
                assertEquals((byte) 7, named.getByte("n"));
                assertEquals((short) 7, named.getShort("N"));
                assertEquals(7, named.getInt("n"));
                assertEquals(7L, named.getLong("n"));
                assertEquals(Long.valueOf(7L), named.getObject("n"));
                assertEquals(Long.valueOf(7L), named.getObject("n", new HashMap<String, Class<?>>()));
                assertEquals(Long.valueOf(7L), named.getObject("n", Long.class));
                assertEquals("text", named.getString("s"));
                assertEquals("text", named.getNString("s"));
                assertTrue(named.getBoolean("b"));
                assertEquals(1.5f, named.getFloat("f"));
                assertEquals(1.5d, named.getDouble("f"));
                assertEquals(new BigDecimal("12.345"), named.getBigDecimal("dec"));
                assertArrayEquals(new byte[] {1, 2}, named.getBytes("bin"));
                assertEquals("10:20:30", named.getString("t"), "a time is bound as its moment shows in UTC");
                assertEquals(row.getString(6), named.getString("d"));
                assertEquals(row.getDate(6), named.getDate("d"));
                assertEquals(row.getDate(6, utc), named.getDate("d", utc));
                assertEquals(row.getTime(7), named.getTime("t"));
                assertEquals(row.getTime(7, utc), named.getTime("t", utc));
                assertEquals(row.getString(8), named.getString("ts"));
                assertEquals(row.getTimestamp(8), named.getTimestamp("ts"));
                assertEquals(row.getTimestamp(8, utc), named.getTimestamp("ts", utc));
                assertNull(named.getString("nothing"));
                assertTrue(named.wasNull());
                assertEquals(0, named.getInt("nothing"));
                assertTrue(named.wasNull());
            }
            for (final String name : new String[] {"getString", "getInt", "getObject", "getBigDecimal", "getDate"}) {
                assertEquals("THROWS SQLException: Parameter not found: nosuch | null | 0",
                    answer(named, CallableStatement.class, name, "nosuch"), name);
            }
            assertEquals("THROWS SQLException: Parameter not found: nosuch | null | 0",
                answer(named, CallableStatement.class, "setInt", "nosuch", 1));
            assertEquals("THROWS SQLException: Parameter not found: nosuch | null | 0",
                answer(named, CallableStatement.class, "registerOutParameter", "nosuch", Types.INTEGER));
            assertEquals("ok", answer(named, CallableStatement.class, "registerOutParameter", "n", Types.INTEGER));
            assertEquals("ok", answer(named, CallableStatement.class, "registerOutParameter", "n", Types.DECIMAL, 2));
            assertEquals("ok",
                answer(named, CallableStatement.class, "registerOutParameter", "n", Types.DECIMAL, "NUMBER"));
            assertEquals("ok", answer(named, CallableStatement.class, "registerOutParameter", 1, Types.DECIMAL, 2));
            assertEquals("ok",
                answer(named, CallableStatement.class, "registerOutParameter", 1, Types.DECIMAL, "NUMBER"));
        }
    }

    /**
     * Every named setter binds what the numbered setter of the same name binds.
     *
     * @param c the connection
     */
    static void everyNamedSetterBindsItsValue(final Connection c) throws SQLException, MalformedURLException {
        final Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        try (CallableStatement call = c.prepareCall("SELECT :a AS a");
             PreparedStatement numbered = c.prepareStatement("SELECT ? AS a")) {
            call.setByte("a", (byte) 5);
            assertEquals("5", cell(call));
            call.setShort("a", (short) 6);
            assertEquals("6", cell(call));
            call.setLong("a", 7_000_000_000L);
            assertEquals("7000000000", cell(call));
            call.setFloat("a", 1.5f);
            assertEquals("1.5", cell(call));
            call.setNString("a", "ń");
            assertEquals("ń", cell(call));
            call.setObject("a", Integer.valueOf(8));
            assertEquals("8", cell(call));
            call.setObject("a", "9", Types.INTEGER);
            assertEquals("9", cell(call));
            call.setObject("a", "text", Types.VARCHAR, 4);
            assertEquals("text", cell(call));
            call.setURL("a", new URL("https://example.com/a?b=1"));
            assertEquals("https://example.com/a?b=1", cell(call));
            call.setNull("a", Types.INTEGER, "NUMBER");
            assertEquals("null", cell(call));

            call.setAsciiStream("a", bytes("abc"));
            assertEquals("abc", cell(call));
            call.setAsciiStream("a", bytes("abc"), 3);
            assertEquals("abc", cell(call));
            call.setAsciiStream("a", bytes("abc"), 3L);
            assertEquals("abc", cell(call));
            call.setBinaryStream("a", new ByteArrayInputStream(new byte[] {1, 2, 3}));
            assertEquals("[1, 2, 3]", cell(call));
            call.setBinaryStream("a", new ByteArrayInputStream(new byte[] {1, 2, 3}), 3);
            assertEquals("[1, 2, 3]", cell(call));
            call.setBinaryStream("a", new ByteArrayInputStream(new byte[] {1, 2, 3}), 3L);
            assertEquals("[1, 2, 3]", cell(call));
            call.setCharacterStream("a", new StringReader("żółw"));
            assertEquals("żółw", cell(call));
            call.setCharacterStream("a", new StringReader("żółw"), 4);
            assertEquals("żółw", cell(call));
            call.setCharacterStream("a", new StringReader("żółw"), 4L);
            assertEquals("żółw", cell(call));
            call.setNCharacterStream("a", new StringReader("żółw"));
            assertEquals("żółw", cell(call));
            call.setNCharacterStream("a", new StringReader("żółw"), 4L);
            assertEquals("żółw", cell(call));
            call.setBlob("a", new ByteArrayInputStream(new byte[] {9, 8}));
            assertEquals("[9, 8]", cell(call));
            call.setBlob("a", new ByteArrayInputStream(new byte[] {9, 8}), 2L);
            assertEquals("[9, 8]", cell(call));
            call.setBlob("a", (Blob) null);
            assertEquals("null", cell(call));
            call.setClob("a", new StringReader("clob"));
            assertEquals("clob", cell(call));
            call.setClob("a", new StringReader("clob"), 4L);
            assertEquals("clob", cell(call));
            final Clob clob = c.createClob();
            clob.setString(1, "a clob's text");
            call.setClob("a", clob);
            assertEquals("a clob's text", cell(call));
            call.setNClob("a", new StringReader("nclob"));
            assertEquals("nclob", cell(call));
            call.setNClob("a", new StringReader("nclob"), 5L);
            assertEquals("nclob", cell(call));
            call.setNClob("a", (NClob) null);
            assertEquals("null", cell(call));

            final Date day = Date.valueOf("2024-03-05");
            final Time time = new Time(37_230_000L);
            final Timestamp moment = new Timestamp(1_709_634_030_000L);
            call.setDate("a", day, utc);
            numbered.setDate(1, day, utc);
            assertEquals(cell(numbered), cell(call));
            call.setTime("a", time, utc);
            assertEquals("10:20:30", cell(call));
            call.setTimestamp("a", moment, utc);
            numbered.setTimestamp(1, moment, utc);
            assertEquals(cell(numbered), cell(call));

            assertEquals("THROWS SQLFeatureNotSupportedException: setRowId not supported | null | 0",
                invoked(call, method(CallableStatement.class, "setRowId", String.class), new Object[] {"a", null}));
            assertEquals("THROWS SQLFeatureNotSupportedException: setSQLXML not supported | null | 0",
                invoked(call, method(CallableStatement.class, "setSQLXML", String.class), new Object[] {"a", null}));
        }
    }

    /** The method of this name whose first parameter is of this type and which takes one more. */
    private static Method method(final Class<?> api, final String name, final Class<?> first) {
        for (final Method method : api.getMethods()) {
            if (method.getName().equals(name) && method.getParameterCount() == 2
                    && method.getParameterTypes()[0] == first) {
                return method;
            }
        }
        throw new IllegalArgumentException(name);
    }

    // ------------------------------------------------------------------ prepared statement

    /**
     * The stream, large-object, URL, array and NULL setters bind the value they are given, and a kind of value the
     * driver has none of is refused.
     *
     * @param c the connection
     */
    static void theRareSettersBindTheirValue(final Connection c) throws SQLException, MalformedURLException {
        try (PreparedStatement bound = c.prepareStatement("SELECT ? AS a")) {
            bound.setURL(1, new URL("https://example.com/a?b=1"));
            assertEquals("https://example.com/a?b=1", cell(bound));
            bound.setURL(1, null);
            assertEquals("null", cell(bound));
            bound.setArray(1, c.createArrayOf("INTEGER", new Object[] {1, 2}));
            assertEquals("[1,2]", cell(bound));
            bound.setArray(1, null);
            assertEquals("null", cell(bound));
            unicodeStream(bound);
            assertEquals("żółw", cell(bound));
            bound.setAsciiStream(1, bytes("abc"));
            assertEquals("abc", cell(bound));
            bound.setAsciiStream(1, bytes("abc"), 3);
            assertEquals("abc", cell(bound));
            bound.setAsciiStream(1, bytes("abc"), 3L);
            assertEquals("abc", cell(bound));
            bound.setBinaryStream(1, new ByteArrayInputStream(new byte[] {1, 2, 3}));
            assertEquals("[1, 2, 3]", cell(bound));
            bound.setBinaryStream(1, new ByteArrayInputStream(new byte[] {1, 2, 3}), 3);
            assertEquals("[1, 2, 3]", cell(bound));
            bound.setBinaryStream(1, new ByteArrayInputStream(new byte[] {1, 2, 3}), 3L);
            assertEquals("[1, 2, 3]", cell(bound));
            bound.setCharacterStream(1, new StringReader("żółw"));
            assertEquals("żółw", cell(bound));
            bound.setCharacterStream(1, new StringReader("żółw"), 4);
            assertEquals("żółw", cell(bound));
            bound.setCharacterStream(1, new StringReader("żółw"), 4L);
            assertEquals("żółw", cell(bound));
            bound.setNCharacterStream(1, new StringReader("żółw"));
            assertEquals("żółw", cell(bound));
            bound.setNCharacterStream(1, new StringReader("żółw"), 4L);
            assertEquals("żółw", cell(bound));
            bound.setNString(1, "ń");
            assertEquals("ń", cell(bound));
            bound.setClob(1, new StringReader("clob"));
            assertEquals("clob", cell(bound));
            bound.setClob(1, new StringReader("clob"), 4L);
            assertEquals("clob", cell(bound));
            final Clob clob = c.createClob();
            clob.setString(1, "a clob's text");
            bound.setClob(1, clob);
            assertEquals("a clob's text", cell(bound));
            bound.setClob(1, (Clob) null);
            assertEquals("null", cell(bound));
            bound.setNClob(1, new StringReader("nclob"));
            assertEquals("nclob", cell(bound));
            bound.setNClob(1, new StringReader("nclob"), 5L);
            assertEquals("nclob", cell(bound));
            bound.setNClob(1, (NClob) null);
            assertEquals("null", cell(bound));
            bound.setBlob(1, new ByteArrayInputStream(new byte[] {9, 8}));
            assertEquals("[9, 8]", cell(bound));
            bound.setBlob(1, new ByteArrayInputStream(new byte[] {9, 8}), 2L);
            assertEquals("[9, 8]", cell(bound));
            bound.setBlob(1, (Blob) null);
            assertEquals("null", cell(bound));
            bound.setString(1, "kept");
            bound.setNull(1, Types.INTEGER);
            assertEquals("null", cell(bound));
            bound.setString(1, "kept");
            bound.setNull(1, Types.INTEGER, "NUMBER");
            try (ResultSet rs = bound.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1));
                assertTrue(rs.wasNull());
            }
            assertEquals("THROWS SQLFeatureNotSupportedException: setRef not supported | null | 0",
                invoked(bound, method(PreparedStatement.class, "setRef", int.class), new Object[] {1, null}));
            assertEquals("THROWS SQLFeatureNotSupportedException: setRowId not supported | null | 0",
                invoked(bound, method(PreparedStatement.class, "setRowId", int.class), new Object[] {1, null}));
            assertEquals("THROWS SQLFeatureNotSupportedException: setSQLXML not supported | null | 0",
                invoked(bound, method(PreparedStatement.class, "setSQLXML", int.class), new Object[] {1, null}));

            bound.clearParameters();
            assertEquals("THROWS SQLException: SQL compilation error: error line 1 at position 7\n"
                + "Bind variable ? not set. | 42601 | 2049", answer(bound, PreparedStatement.class, "executeQuery"));
        }
        try (PreparedStatement create = c.prepareStatement("CREATE OR REPLACE TABLE large_update_rows (a INT)");
             PreparedStatement insert = c.prepareStatement("INSERT INTO large_update_rows VALUES (?), (?), (?)")) {
            assertEquals(0L, create.executeLargeUpdate());
            insert.setInt(1, 1);
            insert.setInt(2, 2);
            insert.setInt(3, 3);
            assertEquals(3L, insert.executeLargeUpdate());
        }
    }

    @SuppressWarnings("deprecation")
    private static void unicodeStream(final PreparedStatement bound) throws SQLException {
        bound.setUnicodeStream(1, bytes("żółw"), 7);
    }

    // ------------------------------------------------------------------ result set

    private static final String ROW = """
        SELECT 7 AS n, 'text' AS s, TO_BINARY('0102', 'HEX') AS bin, NULL::VARCHAR AS nothing, 300 AS big""";

    /**
     * A forward-only, read-only result set answers what it is, reads a small number as a byte, and refuses what it
     * does not offer: the kinds of value the driver has none of, every update, a column that is not there, and every
     * read once it is closed.
     *
     * @param c the connection
     */
    static void aResultSetAnswersWhatItIsAndRefusesTheRest(final Connection c) throws SQLException {
        final java.sql.Statement statement = c.createStatement();
        final ResultSet rs = statement.executeQuery(ROW);
        assertTrue(rs.next());
        assertEquals((byte) 7, rs.getByte(1));
        assertEquals((byte) 7, rs.getByte("N"));
        assertFalse(rs.wasNull());
        assertEquals((byte) 0, rs.getByte("NOTHING"));
        assertTrue(rs.wasNull());
        assertEquals("THROWS SQLException: Cannot convert value in the driver from type:-5 to type:byte, value=300."
            + " | 0A000 | 200038", answer(rs, ResultSet.class, "getByte", "BIG"));
        assertEquals("THROWS SQLException: Cannot convert value in the driver from type:12 to type:byte, value=text."
            + " | 0A000 | 200038", answer(rs, ResultSet.class, "getByte", 2));
        assertEquals("text", rs.getNString(2));
        assertEquals("text", rs.getNString("S"));
        assertNull(rs.getNString("NOTHING"));
        assertTrue(rs.wasNull());

        for (final String name : new String[] {"getAsciiStream", "getUnicodeStream", "getBinaryStream", "getBlob",
            "getRef", "getRowId", "getSQLXML", "getURL"}) {
            assertEquals(UNSUPPORTED, answer(rs, ResultSet.class, name, 2), name);
            assertEquals(UNSUPPORTED, answer(rs, ResultSet.class, name, "S"), name);
        }
        assertEquals(UNSUPPORTED, answer(rs, ResultSet.class, "getCursorName"));
        assertEquals(UNSUPPORTED, answer(rs, ResultSet.class, "refreshRow"));

        assertEquals(ResultSet.TYPE_FORWARD_ONLY, rs.getType());
        assertEquals(ResultSet.CONCUR_READ_ONLY, rs.getConcurrency());
        assertEquals(ResultSet.CLOSE_CURSORS_AT_COMMIT, rs.getHoldability());
        assertEquals(ResultSet.FETCH_FORWARD, rs.getFetchDirection());
        rs.setFetchDirection(ResultSet.FETCH_FORWARD);
        assertEquals(ResultSet.FETCH_FORWARD, rs.getFetchDirection());
        assertEquals(UNSUPPORTED, answer(rs, ResultSet.class, "setFetchDirection", ResultSet.FETCH_REVERSE));
        assertEquals(UNSUPPORTED, answer(rs, ResultSet.class, "setFetchDirection", ResultSet.FETCH_UNKNOWN));
        assertEquals(0, rs.getFetchSize());
        assertSame(statement, rs.getStatement());
        assertNull(rs.getWarnings());
        rs.clearWarnings();
        assertNull(rs.getWarnings());
        assertTrue(rs.isWrapperFor(ResultSet.class));
        assertFalse(rs.isWrapperFor(String.class));
        assertSame(rs, rs.unwrap(ResultSet.class));
        assertEquals("THROWS SQLException: Cannot unwrap to java.lang.String | null | 0",
            answer(rs, ResultSet.class, "unwrap", String.class));

        assertFalse(rs.rowUpdated());
        assertFalse(rs.rowInserted());
        assertFalse(rs.rowDeleted());
        for (final String name : new String[] {"insertRow", "updateRow", "deleteRow", "cancelRowUpdates",
            "moveToInsertRow", "moveToCurrentRow"}) {
            final String refusal = answer(rs, ResultSet.class, name);
            assertTrue(refusal.equals(UNSUPPORTED) || refusal.equals(NOT_UPDATABLE), name + " answers " + refusal);
        }
        int updates = 0;
        for (final Method method : ResultSet.class.getMethods()) {
            if (method.getName().startsWith("update") && method.getParameterCount() > 0) {
                final String refusal = invoked(rs, method, arguments(method));
                assertTrue(refusal.startsWith("THROWS SQLFeatureNotSupportedException: ")
                    || refusal.equals(NOT_UPDATABLE), method + " answers " + refusal);
                updates++;
            }
        }
        assertEquals(86, updates, "every update method of the interface was called");

        for (final int outside : new int[] {0, 6, -1}) {
            assertEquals("THROWS SQLException: Invalid column index: " + outside + " | 22000 | 200032",
                answer(rs, ResultSet.class, "getInt", outside));
            assertEquals("THROWS SQLException: Invalid column index: " + outside + " | 22000 | 200032",
                answer(rs, ResultSet.class, "getByte", outside));
            assertEquals("THROWS SQLException: Invalid column index: " + outside + " | 22000 | 200032",
                answer(rs, ResultSet.class, "getNString", outside));
        }
        for (final String name : new String[] {"getInt", "getByte", "getNString", "getObject", "findColumn"}) {
            assertEquals("THROWS SQLException: Column not found: nosuch | 42703 | 0",
                answer(rs, ResultSet.class, name, "nosuch"), name);
        }
        assertEquals(2, rs.findColumn("S"));
        assertFalse(rs.next());

        rs.close();
        assertTrue(rs.isClosed());
        rs.close();
        final String closed = "THROWS SQLException: Result set has been closed. | 0A000 | 200037";
        assertEquals(closed, answer(rs, ResultSet.class, "getByte", 1));
        assertEquals(closed, answer(rs, ResultSet.class, "getNString", "S"));
        assertEquals(closed, answer(rs, ResultSet.class, "wasNull"));
        assertEquals(closed, answer(rs, ResultSet.class, "findColumn", "N"));
        assertEquals(closed, answer(rs, ResultSet.class, "getStatement"));
        assertEquals(closed, answer(rs, ResultSet.class, "getFetchSize"));
        assertEquals(closed, answer(rs, ResultSet.class, "getWarnings"));
        statement.close();
    }

    /** An argument of each parameter's type: one for a number, the first column's label for a name, else null. */
    private static Object[] arguments(final Method method) {
        final Object[] args = new Object[method.getParameterCount()];
        for (int i = 0; i < args.length; i++) {
            final Class<?> type = method.getParameterTypes()[i];
            if (type == int.class) {
                args[i] = Integer.valueOf(1);
            } else if (type == long.class) {
                args[i] = Long.valueOf(1L);
            } else if (type == short.class) {
                args[i] = Short.valueOf((short) 1);
            } else if (type == byte.class) {
                args[i] = Byte.valueOf((byte) 1);
            } else if (type == float.class) {
                args[i] = Float.valueOf(1f);
            } else if (type == double.class) {
                args[i] = Double.valueOf(1d);
            } else if (type == boolean.class) {
                args[i] = Boolean.TRUE;
            } else if (type == String.class) {
                args[i] = i == 0 ? "N" : "x";
            } else if (type == Reader.class) {
                args[i] = new StringReader("x");
            }
        }
        return args;
    }

    // ------------------------------------------------------------------ database metadata

    /** The metadata's fixed answers of yes or no. */
    private static final String[][] FLAGS = {
        {"allProceduresAreCallable", "false"}, {"allTablesAreSelectable", "true"},
        {"dataDefinitionIgnoredInTransactions", "false"}, {"isCatalogAtStart", "true"}, {"isReadOnly", "false"},
        {"nullPlusNonNullIsNull", "true"}, {"storesLowerCaseIdentifiers", "false"},
        {"storesLowerCaseQuotedIdentifiers", "false"}, {"storesMixedCaseIdentifiers", "false"},
        {"storesMixedCaseQuotedIdentifiers", "true"}, {"storesUpperCaseQuotedIdentifiers", "false"},
        {"supportsANSI92EntryLevelSQL", "true"}, {"supportsANSI92FullSQL", "false"},
        {"supportsANSI92IntermediateSQL", "false"}, {"supportsCatalogsInDataManipulation", "true"},
        {"supportsCatalogsInTableDefinitions", "true"}, {"supportsColumnAliasing", "true"},
        {"supportsConvert", "false"}, {"supportsDataDefinitionAndDataManipulationTransactions", "true"},
        {"supportsDataManipulationTransactionsOnly", "false"}, {"supportsDifferentTableCorrelationNames", "false"},
        {"supportsExpressionsInOrderBy", "true"}, {"supportsExtendedSQLGrammar", "false"},
        {"supportsGroupByBeyondSelect", "true"}, {"supportsIntegrityEnhancementFacility", "false"},
        {"supportsLimitedOuterJoins", "true"}, {"supportsMixedCaseQuotedIdentifiers", "true"},
        {"supportsMultipleOpenResults", "false"}, {"supportsNonNullableColumns", "true"},
        {"supportsOpenCursorsAcrossCommit", "false"}, {"supportsOpenCursorsAcrossRollback", "false"},
        {"supportsOrderByUnrelated", "true"}, {"supportsPositionedDelete", "false"},
        {"supportsPositionedUpdate", "false"}, {"supportsSchemasInDataManipulation", "true"},
        {"supportsSchemasInTableDefinitions", "true"}, {"supportsSelectForUpdate", "false"},
        {"supportsStatementPooling", "false"}, {"supportsStoredProcedures", "true"},
        {"supportsSubqueriesInIns", "true"}, {"supportsSubqueriesInQuantifieds", "false"},
        {"supportsTableCorrelationNames", "true"}, {"usesLocalFilePerTable", "false"}, {"usesLocalFiles", "false"},
    };

    /** The limits the metadata answers 0 for: none is known. */
    private static final String[] UNLIMITED = {"getMaxColumnsInGroupBy", "getMaxColumnsInIndex",
        "getMaxColumnsInOrderBy", "getMaxColumnsInSelect", "getMaxColumnsInTable", "getMaxConnections",
        "getMaxCursorNameLength", "getMaxIndexLength", "getMaxRowSize", "getMaxStatementLength", "getMaxStatements",
        "getMaxTablesInSelect"};

    /** What a result set of each type shows of changes: nothing, a result being a copy of its rows. */
    private static final String[] VISIBILITY = {"ownUpdatesAreVisible", "ownDeletesAreVisible", "ownInsertsAreVisible",
        "othersUpdatesAreVisible", "othersDeletesAreVisible", "othersInsertsAreVisible", "updatesAreDetected",
        "deletesAreDetected", "insertsAreDetected"};

    /**
     * The database metadata's fixed answers, and the catalog questions it does not answer.
     *
     * @param c the connection
     */
    static void theMetadataAnswersItsFixedFacts(final Connection c) throws SQLException {
        final DatabaseMetaData metadata = c.getMetaData();
        for (final String[] flag : FLAGS) {
            assertEquals(flag[1], answer(metadata, DatabaseMetaData.class, flag[0]), flag[0]);
        }
        for (final String limit : UNLIMITED) {
            assertEquals("0", answer(metadata, DatabaseMetaData.class, limit), limit);
        }
        for (final String question : VISIBILITY) {
            for (final int type : new int[] {ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_INSENSITIVE,
                ResultSet.TYPE_SCROLL_SENSITIVE}) {
                assertEquals("false", answer(metadata, DatabaseMetaData.class, question, type), question);
            }
        }
        assertFalse(metadata.supportsConvert(Types.INTEGER, Types.VARCHAR));
        assertEquals(Connection.TRANSACTION_READ_COMMITTED, metadata.getDefaultTransactionIsolation());
        assertEquals(DatabaseMetaData.sqlStateSQL, metadata.getSQLStateType());
        assertSame(metadata, metadata.unwrap(DatabaseMetaData.class));
        assertEquals("THROWS SQLException: " + metadata.getClass().getName()
            + " not unwrappable from java.lang.String | null | 0",
            answer(metadata, DatabaseMetaData.class, "unwrap", String.class));
        assertEquals(UNSUPPORTED, answer(metadata, DatabaseMetaData.class, "autoCommitFailureClosesAllResultSets"));
        assertEquals(UNSUPPORTED, answer(metadata, DatabaseMetaData.class, "generatedKeyAlwaysReturned"));
        assertEquals(unanswered("getClientInfoProperties"),
            answer(metadata, DatabaseMetaData.class, "getClientInfoProperties"));
        assertEquals(unanswered("getAttributes"),
            answer(metadata, DatabaseMetaData.class, "getAttributes", "TEST_DB", "PUBLIC", "%", "%"));
        assertEquals(unanswered("getBestRowIdentifier"), answer(metadata, DatabaseMetaData.class,
            "getBestRowIdentifier", "TEST_DB", "PUBLIC", "T", DatabaseMetaData.bestRowSession, true));
        assertEquals(unanswered("getPseudoColumns"),
            answer(metadata, DatabaseMetaData.class, "getPseudoColumns", "TEST_DB", "PUBLIC", "%", "%"));
        assertEquals(unanswered("getSuperTables"),
            answer(metadata, DatabaseMetaData.class, "getSuperTables", "TEST_DB", "PUBLIC", "%"));
        assertEquals(unanswered("getSuperTypes"),
            answer(metadata, DatabaseMetaData.class, "getSuperTypes", "TEST_DB", "PUBLIC", "%"));
        assertEquals(unanswered("getVersionColumns"),
            answer(metadata, DatabaseMetaData.class, "getVersionColumns", "TEST_DB", "PUBLIC", "T"));
    }

    private static String unanswered(final String question) {
        return "THROWS SQLFeatureNotSupportedException: " + question + " not supported | null | 0";
    }
}
