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

import dev.frostlake.BuildInfo;
import java.io.ByteArrayInputStream;
import java.io.IOException;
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
import java.sql.Driver;
import java.sql.NClob;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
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
    private static final String CLOSED = "THROWS SQLException: Statement is closed. | 0A000 | 200024";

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

    @SuppressWarnings("deprecation")
    private static void unicodeStream(final PreparedStatement bound, final String text, final int length)
            throws SQLException {
        bound.setUnicodeStream(1, bytes(text), length);
    }

    /**
     * A stream or a reader set with a length binds that many of its bytes or characters, all of it when it is
     * shorter, and nothing of it for a length of zero; a negative length is refused.
     *
     * @param c the connection
     */
    static void aStreamBindsTheLengthItIsGiven(final Connection c) throws SQLException {
        try (PreparedStatement bound = c.prepareStatement("SELECT ? AS a");
             CallableStatement call = c.prepareCall("SELECT :a AS a")) {
            bound.setAsciiStream(1, bytes("abc"), 2);
            assertEquals("ab", cell(bound));
            bound.setAsciiStream(1, bytes("abc"), 2L);
            assertEquals("ab", cell(bound));
            bound.setAsciiStream(1, bytes("abc"), 9);
            assertEquals("abc", cell(bound));
            bound.setAsciiStream(1, bytes("abc"), 0);
            assertEquals("", cell(bound));
            unicodeStream(bound, "żółw", 4);
            assertEquals("żó", cell(bound), "a length counts bytes, two to each of these letters");
            bound.setBinaryStream(1, new ByteArrayInputStream(new byte[] {1, 2, 3}), 2);
            assertEquals("[1, 2]", cell(bound));
            bound.setBinaryStream(1, new ByteArrayInputStream(new byte[] {1, 2, 3}), 1L);
            assertEquals("[1]", cell(bound));
            bound.setBlob(1, new ByteArrayInputStream(new byte[] {9, 8, 7}), 2L);
            assertEquals("[9, 8]", cell(bound));
            bound.setCharacterStream(1, new StringReader("żółw"), 2);
            assertEquals("żó", cell(bound), "a reader's length counts characters");
            bound.setCharacterStream(1, new StringReader("żółw"), 3L);
            assertEquals("żół", cell(bound));
            bound.setCharacterStream(1, new StringReader("żółw"), 40L);
            assertEquals("żółw", cell(bound));
            bound.setNCharacterStream(1, new StringReader("żółw"), 1L);
            assertEquals("ż", cell(bound));
            bound.setClob(1, new StringReader("clob"), 2L);
            assertEquals("cl", cell(bound));
            bound.setNClob(1, new StringReader("nclob"), 3L);
            assertEquals("ncl", cell(bound));
            bound.setAsciiStream(1, (InputStream) null, 2);
            assertEquals("null", cell(bound));
            bound.setCharacterStream(1, (Reader) null, 2);
            assertEquals("null", cell(bound));

            call.setAsciiStream("a", bytes("abc"), 1);
            assertEquals("a", cell(call));
            call.setBinaryStream("a", new ByteArrayInputStream(new byte[] {1, 2, 3}), 2L);
            assertEquals("[1, 2]", cell(call));
            call.setCharacterStream("a", new StringReader("żółw"), 2);
            assertEquals("żó", cell(call));
            call.setNCharacterStream("a", new StringReader("żółw"), 3L);
            assertEquals("żół", cell(call));
            call.setClob("a", new StringReader("clob"), 1L);
            assertEquals("c", cell(call));
            call.setNClob("a", new StringReader("nclob"), 2L);
            assertEquals("nc", cell(call));
            call.setBlob("a", new ByteArrayInputStream(new byte[] {9, 8, 7}), 1L);
            assertEquals("[9]", cell(call));

            bound.setString(1, "kept");
            final String negative = "THROWS SQLException: Invalid stream length: -1 | 22000 | 0";
            assertEquals(negative, answer(bound, PreparedStatement.class, "setAsciiStream", 1, bytes("abc"), -1));
            assertEquals(negative, answer(bound, PreparedStatement.class, "setBinaryStream", 1, bytes("abc"), -1L));
            assertEquals(negative,
                answer(bound, PreparedStatement.class, "setCharacterStream", 1, new StringReader("abc"), -1));
            assertEquals(negative,
                answer(bound, PreparedStatement.class, "setClob", 1, new StringReader("abc"), -1L));
            assertEquals(negative, answer(bound, PreparedStatement.class, "setBlob", 1, bytes("abc"), -1L));
            assertEquals("kept", cell(bound), "a refused setter binds nothing");
        }
    }

    private static final String NO_SUCH_PARAMETER = "THROWS SQLException: Invalid parameter index: %d | 22000 | 0";

    /**
     * A setter binds only a position the statement's text has a value for: a {@code ?} counted from 1, or the number
     * a {@code :n} names. A mark inside a text or a comment is no parameter.
     *
     * @param c the connection
     */
    static void aSetterRefusesAPositionTheStatementHasNot(final Connection c) throws SQLException {
        try (PreparedStatement one = c.prepareStatement("SELECT ? AS a")) {
            one.setInt(1, 7);
            for (final int outside : new int[] {0, 2, -1, Integer.MAX_VALUE}) {
                final String refusal = String.format(NO_SUCH_PARAMETER, outside);
                assertEquals(refusal, answer(one, PreparedStatement.class, "setInt", outside, 1));
                assertEquals(refusal, answer(one, PreparedStatement.class, "setString", outside, "x"));
                assertEquals(refusal, answer(one, PreparedStatement.class, "setNull", outside, Types.INTEGER));
                assertEquals(refusal, answer(one, PreparedStatement.class, "setObject", outside, "x"));
                assertEquals(refusal,
                    answer(one, PreparedStatement.class, "setObject", outside, "1", Types.INTEGER));
                assertEquals(refusal, answer(one, PreparedStatement.class, "setBigDecimal", outside, BigDecimal.ONE));
                assertEquals(refusal,
                    answer(one, PreparedStatement.class, "setDate", outside, Date.valueOf("2024-03-05")));
                assertEquals(refusal,
                    answer(one, PreparedStatement.class, "setTimestamp", outside, new Timestamp(0L)));
                assertEquals(refusal, answer(one, PreparedStatement.class, "setBytes", outside, new byte[] {1}));
                assertEquals(refusal, answer(one, PreparedStatement.class, "setAsciiStream", outside, bytes("x")));
                assertEquals(refusal,
                    answer(one, PreparedStatement.class, "setCharacterStream", outside, new StringReader("x"), 1));
                assertEquals(refusal, answer(one, PreparedStatement.class, "setNString", outside, "x"));
            }
            assertEquals("7", cell(one), "the refused setters bound nothing");
        }
        try (PreparedStatement none = c.prepareStatement("SELECT '?' AS a /* ? */ -- ?")) {
            assertEquals(String.format(NO_SUCH_PARAMETER, 1), answer(none, PreparedStatement.class, "setInt", 1, 1));
            assertEquals("?", cell(none));
            assertEquals(0, none.getParameterMetaData().getParameterCount());
        }
        try (PreparedStatement three = c.prepareStatement("SELECT ? AS a, ? AS b, ? AS c")) {
            three.setInt(3, 3);
            three.setInt(1, 1);
            three.setInt(2, 2);
            assertEquals(String.format(NO_SUCH_PARAMETER, 4), answer(three, PreparedStatement.class, "setInt", 4, 4));
            try (ResultSet rs = three.executeQuery()) {
                assertTrue(rs.next());
                assertEquals("1 2 3", rs.getInt(1) + " " + rs.getInt(2) + " " + rs.getInt(3));
            }
        }
        try (PreparedStatement numbered = c.prepareStatement("SELECT :2 AS b, :1 AS a, :2 AS again")) {
            numbered.setString(2, "two");
            numbered.setString(1, "one");
            assertEquals(2, numbered.getParameterMetaData().getParameterCount());
            assertEquals(String.format(NO_SUCH_PARAMETER, 3),
                answer(numbered, PreparedStatement.class, "setString", 3, "three"));
            assertEquals(String.format(NO_SUCH_PARAMETER, 0),
                answer(numbered, PreparedStatement.class, "setString", 0, "zero"));
            try (ResultSet rs = numbered.executeQuery()) {
                assertTrue(rs.next());
                assertEquals("two one two", rs.getString(1) + " " + rs.getString(2) + " " + rs.getString(3));
            }
        }
        try (CallableStatement call = c.prepareCall("SELECT :a AS a, :b AS b")) {
            call.setInt("a", 1);
            call.setInt(2, 2);
            assertEquals(String.format(NO_SUCH_PARAMETER, 3), answer(call, CallableStatement.class, "setInt", 3, 3));
            assertEquals(String.format(NO_SUCH_PARAMETER, 0), answer(call, CallableStatement.class, "setInt", 0, 0));
            assertTrue(call.execute());
            assertEquals("1 2", call.getInt("a") + " " + call.getInt("b"));
        }
    }

    /**
     * A closed prepared or callable statement refuses its setters, its runs, its batch and what it is asked about
     * its parameters, each with the sentence, SQLSTATE and code every other call of a closed statement is refused
     * with.
     *
     * @param c the connection
     */
    static void aClosedStatementRefusesItsBindsAndRuns(final Connection c) throws SQLException {
        final PreparedStatement bound = c.prepareStatement("SELECT ? AS a");
        bound.setInt(1, 1);
        bound.close();
        assertTrue(bound.isClosed());
        closedPreparedCalls(bound, PreparedStatement.class);

        final PreparedStatement unbound = c.prepareStatement("SELECT ? AS a");
        unbound.close();
        assertEquals(CLOSED, answer(unbound, PreparedStatement.class, "executeQuery"),
            "closed is said before a value is missed");

        final CallableStatement call = c.prepareCall("SELECT :a AS a");
        call.setInt("a", 7);
        assertTrue(call.execute());
        assertEquals(7, call.getInt(1));
        assertFalse(call.wasNull());
        call.close();
        assertTrue(call.isClosed());
        closedPreparedCalls(call, CallableStatement.class);
        assertEquals(CLOSED, answer(call, CallableStatement.class, "setInt", "a", 1));
        assertEquals(CLOSED, answer(call, CallableStatement.class, "setString", "a", "x"));
        assertEquals(CLOSED, answer(call, CallableStatement.class, "setNull", "a", Types.INTEGER));
        assertEquals(CLOSED, answer(call, CallableStatement.class, "setAsciiStream", "a", bytes("x")));
        assertEquals(CLOSED, answer(call, CallableStatement.class, "registerOutParameter", 1, Types.INTEGER));
        assertEquals(CLOSED, answer(call, CallableStatement.class, "registerOutParameter", 1, Types.DECIMAL, 2));
        assertEquals(CLOSED, answer(call, CallableStatement.class, "registerOutParameter", "a", Types.INTEGER));
        for (final String getter : new String[] {"getInt", "getString", "getObject", "getBigDecimal", "getBoolean",
            "getLong", "getDouble", "getDate", "getTimestamp", "getBytes", "getNString"}) {
            assertEquals(CLOSED, answer(call, CallableStatement.class, getter, 1), getter);
            assertEquals(CLOSED, answer(call, CallableStatement.class, getter, "a"), getter);
        }
        assertEquals(CLOSED, answer(call, CallableStatement.class, "wasNull"));
    }

    private static void closedPreparedCalls(final PreparedStatement closed, final Class<?> api) {
        assertEquals(CLOSED, answer(closed, api, "setInt", 1, 1));
        assertEquals(CLOSED, answer(closed, api, "setInt", 5, 1), "closed is said before the position is looked at");
        assertEquals(CLOSED, answer(closed, api, "setString", 1, "x"));
        assertEquals(CLOSED, answer(closed, api, "setNull", 1, Types.INTEGER));
        assertEquals(CLOSED, answer(closed, api, "setNull", 1, Types.INTEGER, "NUMBER"));
        assertEquals(CLOSED, answer(closed, api, "setBoolean", 1, true));
        assertEquals(CLOSED, answer(closed, api, "setLong", 1, 1L));
        assertEquals(CLOSED, answer(closed, api, "setDouble", 1, 1d));
        assertEquals(CLOSED, answer(closed, api, "setBigDecimal", 1, BigDecimal.ONE));
        assertEquals(CLOSED, answer(closed, api, "setBytes", 1, new byte[] {1}));
        assertEquals(CLOSED, answer(closed, api, "setDate", 1, Date.valueOf("2024-03-05")));
        assertEquals(CLOSED, answer(closed, api, "setTime", 1, new Time(0L)));
        assertEquals(CLOSED, answer(closed, api, "setTimestamp", 1, new Timestamp(0L)));
        assertEquals(CLOSED, answer(closed, api, "setObject", 1, "x"));
        assertEquals(CLOSED, answer(closed, api, "setObject", 1, "1", Types.INTEGER));
        assertEquals(CLOSED, answer(closed, api, "setObject", 1, "1", Types.DECIMAL, 2));
        assertEquals(CLOSED, answer(closed, api, "setNString", 1, "x"));
        assertEquals(CLOSED, answer(closed, api, "setAsciiStream", 1, bytes("x")));
        assertEquals(CLOSED, answer(closed, api, "setAsciiStream", 1, bytes("x"), 1));
        assertEquals(CLOSED, answer(closed, api, "setBinaryStream", 1, bytes("x"), 1L));
        assertEquals(CLOSED, answer(closed, api, "setCharacterStream", 1, new StringReader("x")));
        assertEquals(CLOSED, answer(closed, api, "setClob", 1, new StringReader("x")));
        assertEquals(CLOSED, answer(closed, api, "setBlob", 1, bytes("x")));
        assertEquals(CLOSED, answer(closed, api, "clearParameters"));
        assertEquals(CLOSED, answer(closed, api, "getParameterMetaData"));
        assertEquals(CLOSED, answer(closed, api, "executeQuery"));
        assertEquals(CLOSED, answer(closed, api, "executeUpdate"));
        assertEquals(CLOSED, answer(closed, api, "executeLargeUpdate"));
        assertEquals(CLOSED, answer(closed, api, "execute"));
        assertEquals(CLOSED, answer(closed, api, "addBatch"));
        assertEquals(CLOSED, answer(closed, api, "clearBatch"));
        assertEquals(CLOSED, answer(closed, api, "executeBatch"));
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
        final Statement statement = c.createStatement();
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
        rs.setFetchSize(10);
        assertEquals(10, rs.getFetchSize(), "the size is kept as set, a hint no read depends on");
        rs.setFetchSize(0);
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
            assertEquals(UNSUPPORTED, answer(rs, ResultSet.class, name), name);
        }
        int updates = 0;
        for (final Method method : ResultSet.class.getMethods()) {
            if (method.getName().startsWith("update") && method.getParameterCount() > 0) {
                assertEquals(UNSUPPORTED, invoked(rs, method, arguments(method)), method.toString());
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
        assertEquals(closed, answer(rs, ResultSet.class, "setFetchSize", 10));
        assertEquals(closed, answer(rs, ResultSet.class, "getCharacterStream", 2));
        assertEquals(closed, answer(rs, ResultSet.class, "getClob", "S"));
        assertEquals(UNSUPPORTED, answer(rs, ResultSet.class, "insertRow"), "a write is refused closed as open");
        assertEquals(UNSUPPORTED, answer(rs, ResultSet.class, "updateInt", 1, 1));
        assertEquals(UNSUPPORTED, answer(rs, ResultSet.class, "updateInt", "N", 1));
        statement.close();
    }

    /**
     * A column's text is read as a character stream and as a CLOB, by position and by label, whatever the column's
     * type; a NULL is no stream and no CLOB.
     *
     * @param c the connection
     */
    static void aColumnsTextReadsAsAStreamAndAsAClob(final Connection c) throws SQLException, IOException {
        try (Statement statement = c.createStatement(); ResultSet rs = statement.executeQuery(ROW)) {
            assertTrue(rs.next());
            assertEquals("text", read(rs.getCharacterStream(2)));
            assertEquals("text", read(rs.getCharacterStream("S")));
            assertEquals("7", read(rs.getCharacterStream("N")));
            assertEquals(rs.getString("BIN"), read(rs.getCharacterStream("BIN")));
            assertNull(rs.getCharacterStream(4));
            assertTrue(rs.wasNull());
            assertNull(rs.getCharacterStream("NOTHING"));

            final Clob clob = rs.getClob(2);
            assertEquals(4L, clob.length());
            assertEquals("text", clob.getSubString(1, 4));
            assertEquals("ex", clob.getSubString(2, 2));
            assertEquals("text", read(clob.getCharacterStream()));
            assertEquals("text", rs.getClob("S").getSubString(1, 4));
            assertEquals("300", rs.getClob("BIG").getSubString(1, 3));
            assertNull(rs.getClob(4));
            assertTrue(rs.wasNull());
            assertNull(rs.getClob("NOTHING"));
            try (PreparedStatement bound = c.prepareStatement("SELECT ? AS a")) {
                bound.setClob(1, clob);
                assertEquals("text", cell(bound), "a CLOB read from a result binds its text");
            }

            for (final int outside : new int[] {0, 6}) {
                assertEquals("THROWS SQLException: Invalid column index: " + outside + " | 22000 | 200032",
                    answer(rs, ResultSet.class, "getCharacterStream", outside));
                assertEquals("THROWS SQLException: Invalid column index: " + outside + " | 22000 | 200032",
                    answer(rs, ResultSet.class, "getClob", outside));
            }
            assertEquals("THROWS SQLException: Column not found: nosuch | 42703 | 0",
                answer(rs, ResultSet.class, "getCharacterStream", "nosuch"));
            assertEquals("THROWS SQLException: Column not found: nosuch | 42703 | 0",
                answer(rs, ResultSet.class, "getClob", "nosuch"));
        }
    }

    private static String read(final Reader reader) throws IOException {
        final StringBuilder text = new StringBuilder();
        for (int c = reader.read(); c != -1; c = reader.read()) {
            text.append((char) c);
        }
        return text.toString();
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
        assertEquals(UNSUPPORTED, answer(metadata, DatabaseMetaData.class, "isWrapperFor", DatabaseMetaData.class),
            "the account's driver unwraps and refuses this question");
        assertEquals(UNSUPPORTED, answer(metadata, DatabaseMetaData.class, "isWrapperFor", String.class));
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

    /**
     * The product and the driver are the build's version, the same one {@code CURRENT_VERSION()} answers, and the
     * major and minor numbers are that version's first two.
     *
     * @param c the connection
     */
    static void theVersionsAreTheBuilds(final Connection c) throws SQLException {
        final DatabaseMetaData metadata = c.getMetaData();
        final String version = BuildInfo.version();
        assertTrue(version.matches("\\d+\\.\\d+\\.\\d+(-SNAPSHOT)?"), version);
        assertEquals(version, metadata.getDatabaseProductVersion());
        assertEquals(version, metadata.getDriverVersion());
        try (Statement statement = c.createStatement();
             ResultSet rs = statement.executeQuery("SELECT CURRENT_VERSION()")) {
            assertTrue(rs.next());
            assertEquals(rs.getString(1), metadata.getDatabaseProductVersion());
        }
        final String[] numbers = version.split("[.-]");
        assertEquals(Integer.parseInt(numbers[0]), metadata.getDatabaseMajorVersion());
        assertEquals(Integer.parseInt(numbers[1]), metadata.getDatabaseMinorVersion());
        assertEquals(Integer.parseInt(numbers[0]), metadata.getDriverMajorVersion());
        assertEquals(Integer.parseInt(numbers[1]), metadata.getDriverMinorVersion());
        final Driver driver = new DatabaseDriver();
        assertEquals(Integer.parseInt(numbers[0]), driver.getMajorVersion());
        assertEquals(Integer.parseInt(numbers[1]), driver.getMinorVersion());
        assertEquals(4, metadata.getJDBCMajorVersion());
        assertEquals(2, metadata.getJDBCMinorVersion());
    }

    /**
     * The privileges on a table are listed one row each with the seven JDBC columns, by a table and a schema
     * pattern; no table pattern lists nothing. No privilege is granted on a column, so that listing has its eight
     * columns and no row.
     *
     * @param c the connection
     */
    static void thePrivilegeListingsAnswer(final Connection c) throws SQLException {
        final DatabaseMetaData metadata = c.getMetaData();
        final String database;
        final String schema;
        try (Statement statement = c.createStatement()) {
            statement.execute("CREATE OR REPLACE TABLE privilege_rows (a INT)");
            statement.execute("CREATE OR REPLACE TABLE privilege_other (a INT)");
            statement.execute("CREATE ROLE IF NOT EXISTS privilege_reader");
            statement.execute("GRANT SELECT, INSERT ON TABLE privilege_rows TO ROLE privilege_reader");
            try (ResultSet rs = statement.executeQuery("SELECT CURRENT_DATABASE(), CURRENT_SCHEMA()")) {
                assertTrue(rs.next());
                database = rs.getString(1);
                schema = rs.getString(2);
            }
        }
        try {
            final String granted = listed(metadata.getTablePrivileges(database, schema, "PRIVILEGE_ROWS"));
            assertEquals(TABLE_PRIVILEGE_COLUMNS + PRIVILEGE_ROWS.replace("DB", database).replace("SC", schema),
                granted);
            assertEquals(granted, listed(metadata.getTablePrivileges(database, "%", "PRIVILEGE\\_RO%")));
            assertEquals(granted, listed(metadata.getTablePrivileges(database, null, "PRIVILEGE_ROWS")));
            assertEquals(TABLE_PRIVILEGE_COLUMNS, listed(metadata.getTablePrivileges(database, schema, null)));
            assertEquals(TABLE_PRIVILEGE_COLUMNS, listed(metadata.getTablePrivileges(database, schema, "NO_SUCH")));
            assertEquals(TABLE_PRIVILEGE_COLUMNS,
                listed(metadata.getTablePrivileges(database, "NO_SUCH", "PRIVILEGE_ROWS")));
            assertEquals(TABLE_PRIVILEGE_COLUMNS,
                listed(metadata.getTablePrivileges("NO_SUCH_DB", schema, "PRIVILEGE_ROWS")));
            assertEquals(TABLE_PRIVILEGE_COLUMNS,
                listed(metadata.getTablePrivileges(database, schema, "privilege_rows")), "a name as stored");

            final String columns = "TABLE_CAT|TABLE_SCHEM|TABLE_NAME|COLUMN_NAME|GRANTOR|GRANTEE|PRIVILEGE|"
                + "IS_GRANTABLE\n";
            assertEquals(columns, listed(metadata.getColumnPrivileges(database, schema, "PRIVILEGE_ROWS", "%")));
            assertEquals(columns, listed(metadata.getColumnPrivileges(null, null, "PRIVILEGE_ROWS", null)));
        } finally {
            try (Statement statement = c.createStatement()) {
                statement.execute("DROP TABLE IF EXISTS privilege_rows");
                statement.execute("DROP TABLE IF EXISTS privilege_other");
                statement.execute("DROP ROLE IF EXISTS privilege_reader");
            }
        }
        assertEquals(unanswered("getProcedureColumns"),
            answer(metadata, DatabaseMetaData.class, "getProcedureColumns", "TEST_DB", "PUBLIC", "%", "%"));
        assertEquals(unanswered("getFunctionColumns"),
            answer(metadata, DatabaseMetaData.class, "getFunctionColumns", "TEST_DB", "PUBLIC", "%", "%"));
    }

    private static final String TABLE_PRIVILEGE_COLUMNS =
        "TABLE_CAT|TABLE_SCHEM|TABLE_NAME|GRANTOR|GRANTEE|PRIVILEGE|IS_GRANTABLE\n";

    private static final String PRIVILEGE_ROWS = """
        DB|SC|PRIVILEGE_ROWS|SYSADMIN|PRIVILEGE_READER|INSERT|NO
        DB|SC|PRIVILEGE_ROWS|SYSADMIN|SYSADMIN|OWNERSHIP|YES
        DB|SC|PRIVILEGE_ROWS|SYSADMIN|PRIVILEGE_READER|SELECT|NO
        """;

    /** A listing's column labels, then its rows, a line each. */
    private static String listed(final ResultSet rs) throws SQLException {
        final StringBuilder text = new StringBuilder();
        try (rs) {
            final int columns = rs.getMetaData().getColumnCount();
            for (int i = 1; i <= columns; i++) {
                text.append(i == 1 ? "" : "|").append(rs.getMetaData().getColumnLabel(i));
            }
            text.append('\n');
            while (rs.next()) {
                for (int i = 1; i <= columns; i++) {
                    text.append(i == 1 ? "" : "|").append(rs.getString(i));
                }
                text.append('\n');
            }
        }
        return text.toString();
    }

    /**
     * An array or object laid out across lines, a block's answer or a query's at a JSON_INDENT, spells NaN and the
     * infinities as the bare words its compact text spells them, never as the strings of the same letters.
     *
     * @param c the connection
     */
    static void aNonFiniteNumberIsBareInALaidOutAnswer(final Connection c) throws SQLException {
        try (Statement statement = c.createStatement()) {
            assertEquals("[\nNaN,\nInfinity,\n-Infinity,\n1.5,\n\"NaN\"\n]", text(statement, """
                BEGIN
                  LET x FLOAT := 'NaN'::FLOAT;
                  RETURN ARRAY_CONSTRUCT(x, 'inf'::FLOAT, '-inf'::FLOAT, 1.5, 'NaN');
                END;"""));
            assertEquals("{\n\"a\": NaN,\n\"b\": \"Infinity\"\n}", text(statement,
                "BEGIN LET x FLOAT := 'NaN'::FLOAT; RETURN OBJECT_CONSTRUCT('a', x, 'b', 'Infinity'); END;"));
            assertEquals("[NaN,\"NaN\",-Infinity]",
                text(statement, "SELECT ARRAY_CONSTRUCT('NaN'::FLOAT, 'NaN', '-inf'::FLOAT)"));
            statement.execute("ALTER SESSION SET JSON_INDENT = 2");
            try {
                assertEquals("[\n  NaN,\n  \"NaN\",\n  -Infinity\n]",
                    text(statement, "SELECT ARRAY_CONSTRUCT('NaN'::FLOAT, 'NaN', '-inf'::FLOAT)"));
                assertEquals("{\n  \"a\": [\n    Infinity\n  ]\n}",
                    text(statement, "SELECT OBJECT_CONSTRUCT('a', ARRAY_CONSTRUCT('inf'::FLOAT))"));
            } finally {
                statement.execute("ALTER SESSION UNSET JSON_INDENT");
            }
        }
    }

    /**
     * SHOW ACCOUNTS tells when the engine's own account was created as the one moment it is, at the session's
     * offset, as its TIMESTAMP_LTZ column says.
     *
     * @param c the connection
     */
    static void theAccountsCreationIsAMomentInTheSessionsZone(final Connection c) throws SQLException {
        try (Statement statement = c.createStatement()) {
            statement.execute("USE ROLE ORGADMIN");
            try {
                for (final String[] zone : new String[][] {{"UTC", "2020-01-01 00:00:00.000 Z"},
                    {"Asia/Tokyo", "2020-01-01 09:00:00.000 +0900"},
                    {"America/Los_Angeles", "2019-12-31 16:00:00.000 -0800"}}) {
                    statement.execute("ALTER SESSION SET TIMEZONE = '" + zone[0] + "'");
                    try (ResultSet rs = statement.executeQuery("SHOW ACCOUNTS")) {
                        assertTrue(rs.next());
                        assertEquals("TIMESTAMPLTZ",
                            rs.getMetaData().getColumnTypeName(rs.findColumn("created_on")));
                        assertEquals(zone[1], rs.getString("created_on"), zone[0]);
                        assertEquals(1_577_836_800_000L, rs.getTimestamp("created_on").getTime(), zone[0]);
                    }
                }
            } finally {
                statement.execute("ALTER SESSION UNSET TIMEZONE");
                statement.execute("USE ROLE SYSADMIN");
            }
        }
    }

    private static String text(final Statement statement, final String sql) throws SQLException {
        try (ResultSet rs = statement.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getString(1);
        }
    }

    private static String unanswered(final String question) {
        return "THROWS SQLFeatureNotSupportedException: " + question + " not supported | null | 0";
    }
}
