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

package dev.frostlake;

import dev.frostlake.executor.commands.FailureCode;
import dev.frostlake.executor.expressions.IntervalCells;
import dev.frostlake.storage.ColumnSource;
import dev.frostlake.storage.ResultSetColumn;
import dev.frostlake.types.ArrayType;
import dev.frostlake.types.BinaryType;
import dev.frostlake.types.BooleanType;
import dev.frostlake.types.ColumnLengths;
import dev.frostlake.types.DataType;
import dev.frostlake.types.DateTimeType;
import dev.frostlake.types.GeographyType;
import dev.frostlake.types.GeometryType;
import dev.frostlake.types.IntervalDayTimeType;
import dev.frostlake.types.IntervalYearMonthType;
import dev.frostlake.types.MapType;
import dev.frostlake.types.NumericType;
import dev.frostlake.types.ObjectType;
import dev.frostlake.types.StringType;
import dev.frostlake.types.StructuredArrayType;
import dev.frostlake.types.StructuredObjectType;
import dev.frostlake.types.UuidType;
import dev.frostlake.types.VariantType;
import dev.frostlake.types.VectorType;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Period;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * Holds what a JDBC driver answered against what the engine answered it with, for the harnesses that run the suite
 * through a driver. The engine's own result is where a test's values and types come from there, so a driver that names
 * a column wrongly, reports another width or drops a scale would go unseen: here each difference fails the test, as an
 * assertion error, which a test expecting the statement's refusal does not take for one.
 *
 * <p>The widths a type owes are written out here, apart from the driver's own table of them:
 *
 * <pre>
 *   type                      precision   scale      display size
 *   NUMBER(p,s)               p           s          p + 1, one more when s &gt; 0
 *   DECFLOAT                  38          0          40
 *   FLOAT                     0           0          24
 *   DATE                      10          0          10
 *   TIME(f)                   8           f          8
 *   TIMESTAMP_NTZ(f)          23          f          23
 *   TIMESTAMP_LTZ(f), _TZ(f)  25          f          25
 *   BOOLEAN                   0           0          5
 *   VECTOR                    0           0          25
 *   an interval               0           its fields 25
 *   VARCHAR(n), BINARY(n)     n           0          n
 *   any other                 0           0          0
 * </pre>
 */
final class DriverAnswerAudit {

    private DriverAnswerAudit() {
    }

    /**
     * Fails unless the driver describes the columns as the engine does: their number, and each one's name, type,
     * precision, scale, display size, nullability and source.
     *
     * @param sql the statement
     * @param driver the driver's description
     * @param engine the engine's columns
     * @throws SQLException when the driver cannot describe a column
     */
    static void requireColumns(final String sql, final ResultSetMetaData driver, final List<ResultSetColumn> engine)
            throws SQLException {
        if (driver.getColumnCount() != engine.size()) {
            fail("The driver answered " + driver.getColumnCount() + " column(s) where the engine answered "
                + engine.size() + ": " + sql);
        }
        for (int i = 1; i <= engine.size(); i++) {
            final ResultSetColumn column = engine.get(i - 1);
            final String owed = owed(column);
            final String told = told(driver, i);
            if (!owed.equals(told)) {
                fail("The driver described column " + i + " as\n    " + told + "\nwhere the engine's is\n    " + owed
                    + "\n" + sql);
            }
        }
    }

    /** The driver's description of a column, in one line. */
    private static String told(final ResultSetMetaData driver, final int column) throws SQLException {
        return line(driver.getColumnLabel(column), driver.getColumnName(column), driver.getColumnTypeName(column),
            driver.getPrecision(column), driver.getScale(column), driver.getColumnDisplaySize(column),
            driver.isNullable(column) != ResultSetMetaData.columnNoNulls,
            driver.getCatalogName(column), driver.getSchemaName(column), driver.getTableName(column));
    }

    /** The description the engine's column owes, in the same line. */
    private static String owed(final ResultSetColumn column) {
        final DataType type = column.getDataType();
        final ColumnSource source = column.getSource();
        String name = "VARCHAR";
        int precision = 0;
        int scale = 0;
        int size = 0;
        if (type instanceof NumericType) {
            final NumericType number = (NumericType) type;
            if (NumericType.isDecfloat(type)) {
                name = "DECFLOAT";
                precision = 38;
                size = 40;
            } else if (NumericType.isApproximate(type)) {
                name = "DOUBLE";
                size = 24;
            } else {
                // A file transfer's size is the one DECIMAL, which counts a decimal point fraction or none.
                final boolean transfer = "DECIMAL".equals(number.getName());
                name = transfer ? "DECIMAL" : "NUMBER";
                precision = number.getPrecision();
                scale = number.getScale();
                size = precision + 1 + (transfer || scale > 0 ? 1 : 0);
            }
        } else if (type instanceof DateTimeType) {
            name = type.getName().toUpperCase(Locale.ROOT).replace("_", "");
            precision = "DATE".equals(name) ? 10 : "TIME".equals(name) ? 8 : "TIMESTAMPNTZ".equals(name) ? 23 : 25;
            scale = "DATE".equals(name) ? 0 : ((DateTimeType) type).getPrecision();
            size = precision;
        } else if (type instanceof IntervalDayTimeType) {
            name = "INTERVAL_DAY_TIME";
            scale = ((IntervalDayTimeType) type).getQualifier().driverScale();
            size = 25;
        } else if (type instanceof IntervalYearMonthType) {
            name = "INTERVAL_YEAR_MONTH";
            scale = ((IntervalYearMonthType) type).getQualifier().driverScale();
            size = 25;
        } else if (type instanceof BooleanType) {
            name = "BOOLEAN";
            size = 5;
        } else if (type instanceof VectorType) {
            name = "VECTOR";
            size = 25;
        } else if (type instanceof BinaryType || type instanceof StringType && !(type instanceof UuidType)) {
            name = type instanceof BinaryType ? "BINARY" : "VARCHAR";
            precision = ColumnLengths.of(type).intValue();
            size = precision;
        } else if (type instanceof VariantType) {
            name = "VARIANT";
        } else if (type instanceof ObjectType || type instanceof StructuredObjectType || type instanceof MapType) {
            name = "OBJECT";
        } else if (type instanceof ArrayType || type instanceof StructuredArrayType) {
            name = "ARRAY";
        } else if (type instanceof GeographyType) {
            name = "GEOGRAPHY";
        } else if (type instanceof GeometryType) {
            name = "GEOMETRY";
        } else if (type != null) {
            name = type.getName();
        }
        return line(column.getName(), column.getName(), name, precision, scale, size, column.isDescribedNullable(),
            source == null ? "" : source.getDatabase(), source == null ? "" : source.getSchema(),
            source == null ? "" : source.getTable());
    }

    private static String line(final String label, final String name, final String type, final int precision,
                               final int scale, final int size, final boolean nullable, final String database,
                               final String schema, final String table) {
        return "\"" + label + "\" (" + name + ") " + type + " precision " + precision + " scale " + scale + " size "
            + size + (nullable ? " nullable" : " not null") + " of [" + database + "." + schema + "." + table + "]";
    }

    /**
     * Fails unless a decimal the driver answered has the engine's scale, the cell's own or its column's: 5.00 of a
     * NUMBER(10,2) is not 5.
     *
     * @param sql the statement
     * @param driver the driver's value
     * @param engine the engine's cell
     * @param column the engine's column
     */
    static void requireScale(final String sql, final Object driver, final Object engine, final ResultSetColumn column) {
        final DataType type = column.getDataType();
        if (!(driver instanceof BigDecimal) || !(type instanceof NumericType) || NumericType.isApproximate(type)
                || NumericType.isDecfloat(type) || driver.equals(engine)) {
            return;
        }
        final int scale = ((NumericType) type).getScale();
        if (((BigDecimal) driver).scale() != scale) {
            fail("The driver answered " + driver + " in column " + column.getName() + ", whose scale is " + scale
                + ", where the engine's cell is " + engine + ": " + sql);
        }
    }

    /**
     * Fails unless a cell read through the driver is the engine's: the same value, or one of the same text.
     *
     * @param sql the statement
     * @param read the driver's value in the engine's shape
     * @param engine the engine's cell
     * @param column the engine's column
     */
    static void requireCell(final String sql, final Object read, final Object engine, final ResultSetColumn column) {
        if (!Objects.equals(read, engine) && !String.valueOf(read).equals(String.valueOf(engine))) {
            fail("The driver answered " + shown(read) + " in column " + column.getName() + " where the engine's cell is "
                + shown(engine) + ": " + sql);
        }
    }

    private static String shown(final Object value) {
        return value == null ? "NULL" : value + " (" + value.getClass().getSimpleName() + ")";
    }

    /**
     * Fails unless an interval's text names the engine's interval: a count of nanoseconds or months, a
     * {@link Duration} or a {@link Period}, by the driver and the column's width.
     *
     * @param sql the statement
     * @param text the driver's text, or null
     * @param engine the engine's cell, or null
     */
    static void requireInterval(final String sql, final String text, final Object engine) {
        final BigInteger owed = engine == null ? null : IntervalCells.number(engine);
        final BigInteger told = text == null ? null : intervalCount(sql, text);
        if (owed == null ? told != null : !owed.equals(told)) {
            fail("The driver answered the interval " + text + " where the engine's counts " + owed + ": " + sql);
        }
    }

    private static BigInteger intervalCount(final String sql, final String text) {
        if (text.startsWith("PT")) {
            final Duration duration = Duration.parse(text);
            return BigInteger.valueOf(duration.getSeconds()).multiply(BigInteger.valueOf(1_000_000_000L))
                .add(BigInteger.valueOf(duration.getNano()));
        }
        if (text.startsWith("P")) {
            final Period period = Period.parse(text);
            return period.getDays() != 0 ? null : BigInteger.valueOf(period.toTotalMonths());
        }
        try {
            return new BigInteger(text);
        } catch (final NumberFormatException noCount) {
            return fail("The driver answered an interval as \"" + text + "\": " + sql);
        }
    }

    /**
     * Fails unless a refusal reached the client whole: in the engine's words, and with the code and the state of its
     * family where it has one.
     *
     * @param sql the statement
     * @param told what the driver threw
     * @param failure what the engine refused the statement with
     */
    static void requireRefusal(final String sql, final SQLException told, final RuntimeException failure) {
        final String owedText = failure.getMessage();
        if (owedText == null ? told.getMessage() != null : !owedText.equals(told.getMessage())) {
            fail("The driver reported \"" + told.getMessage() + "\" where the engine refused the statement with \""
                + owedText + "\": " + sql, told);
        }
        final FailureCode family = FailureCode.ofClient(failure);
        if (family != null && (family.code() != told.getErrorCode() || !family.state().equals(told.getSQLState()))) {
            fail("The driver reported code " + told.getErrorCode() + " and state " + told.getSQLState()
                + " where the refusal \"" + owedText + "\" carries " + family.code() + " and " + family.state() + ": "
                + sql, told);
        }
    }
}
