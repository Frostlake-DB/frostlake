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
package dev.frostlake.executor;

import dev.frostlake.executor.expressions.Expression;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.TableColumn;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.ResultSetColumn;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.RowsAtPoint;
import dev.frostlake.types.BinaryType;
import dev.frostlake.types.BooleanType;
import dev.frostlake.types.DataType;
import dev.frostlake.types.DateTimeType;
import dev.frostlake.types.IntervalDayTimeType;
import dev.frostlake.types.IntervalYearMonthType;
import dev.frostlake.types.NumericType;
import dev.frostlake.types.StringType;
import dev.frostlake.values.DayTimeInterval;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a catalog column's stored rows tell the planner besides a numeric interval, read over the whole table as
 * the account's statistics are: whether every row holds one value that is never NULL, the least and the greatest
 * text a column holds, and whether any row is NULL. The account keeps these for every scalar family — a VARCHAR, a
 * FLOAT, a DATE, a BOOLEAN, a BINARY, a timestamp or an INTERVAL column holding one value is read as that value —
 * but not for a VARIANT, an ARRAY or an OBJECT. Text is ordered by code point, the order of its UTF-8 bytes. A
 * column is read once per instance.
 */
public final class StoredColumnValues {

    private final QueryExecutor executor;
    private final Map<String, Boolean> oneValue = new HashMap<>();
    private final Map<String, String[]> textRanges = new HashMap<>();
    private final Map<String, Boolean> nulls = new HashMap<>();
    private final Map<String, Boolean> onlyNulls = new HashMap<>();
    /** Whether the rows a reader is handed hold a NULL, where the stored ones may not tell. */
    private final Map<String, Boolean> nullsAsRead = new HashMap<>();
    private final Map<String, Object> firstValues = new HashMap<>();
    /** The versions of tables' rows read at a point, in the order they were met. */
    private final List<RowsAtPoint> versions = new ArrayList<>();
    /** Each whole-number column's least and greatest value, an empty array where it holds none or another value. */
    private final Map<String, BigInteger[]> wholeRanges = new HashMap<>();

    /** What each common table expression's columns answer NULL by, null where its definition cannot be read. */
    private final Map<ResultSet, Boolean[]> definitions = new IdentityHashMap<>();

    /**
     * @param executor the executor whose storage the rows are read from
     */
    public StoredColumnValues(final QueryExecutor executor) {
        this.executor = executor;
    }

    /**
     * Whether the statistics of a select's one relation settle a condition over it.
     *
     * @param condition    the condition
     * @param relation     the relation
     * @param aliasToTable the names a qualified column reaches it by, or null
     * @return TRUE or FALSE where every row answers so, null where the statistics leave it open
     */
    Boolean settles(final Expression condition, final Table relation, final Map<String, Table> aliasToTable) {
        final Map<String, Table> relations = new HashMap<>();
        if (aliasToTable != null) {
            relations.putAll(aliasToTable);
        }
        if (relations.isEmpty()) {
            relations.put(relation.getName(), relation);
        }
        return new CorrelatedFilterFold(executor, relations).settles(condition);
    }

    /**
     * What the statistics of a relation settle a written condition over it to.
     *
     * @param condition the condition as written
     * @param names     the relation by the names a qualified column reaches it by
     * @return the one answer every row gives, or null where the statistics leave it open
     */
    Boolean settles(final String condition, final Map<String, Table> names) {
        return new CorrelatedFilterFold(executor, names).settles(condition);
    }

    /**
     * Whether the statistics of a relation prove that a written condition over it keeps no row; a NULL it holds is
     * kept by none.
     *
     * @param condition the condition as written
     * @param names     the relation by the names a qualified column reaches it by
     * @return whether no row satisfies it; false where the statistics leave it open
     */
    boolean excludes(final String condition, final Map<String, Table> names) {
        final CorrelatedFilterFold fold = new CorrelatedFilterFold(executor, names);
        return Boolean.FALSE.equals(fold.settles(condition)) || fold.filtersEveryRow(condition);
    }

    /**
     * Tells the columns of a relation read from a common table expression whether its definition may answer NULL in
     * them, judged by the rows of the tables it reads: over an {@code nn.k} declared nullable that holds no NULL,
     * {@code WITH c AS (SELECT k FROM nn) SELECT k NOT IN (SELECT k FROM c) FROM o} answers as the query over
     * {@code nn} does, {@code SELECT * FROM nn} and a column list alike (live-verified). A recursive expression, and
     * one that cannot be read on its own, keeps what its result tells.
     *
     * @param relation the relation the reader is handed
     * @param result   the expression's result
     * @param name     the expression's name
     * @param scope    the expressions in scope where it is read
     */
    void tellOfDefinition(final Table relation, final ResultSet result, final String name,
                          final Map<String, ResultSet> scope) {
        Boolean[] nullable = definitions.get(result);
        if (nullable == null && !definitions.containsKey(result)) {
            definitions.put(result, null);
            nullable = definedNulls(CteDefinitions.of(result), name, scope);
            definitions.put(result, nullable);
        }
        for (int i = 0; nullable != null && nullable.length == relation.columnCount() && i < nullable.length; i++) {
            relation.columnAt(i).setHeldNull(nullable[i]);
        }
    }

    /** Whether each column a definition answers may be NULL, read for its shape alone; null where it cannot be. */
    private Boolean[] definedNulls(final FrostlakeParser.CteDefinitionContext definition, final String name,
                                   final Map<String, ResultSet> scope) {
        if (definition == null || executor.isRecursiveCte(definition, name)) {
            return null;
        }
        final Map<String, ResultSet> others = new HashMap<>(scope);
        others.remove(name);
        final boolean previous = RelationShapeOnly.begin();
        try {
            final List<ResultSetColumn> columns = executor.executeSelectFromContextWithCTEs(
                definition.selectStatement(), new HashMap<String, Object>(), others).getColumns();
            final Boolean[] nullable = new Boolean[columns.size()];
            for (int i = 0; i < nullable.length; i++) {
                nullable[i] = Boolean.valueOf(NullableAntiJoins.answersNull(columns.get(i)));
            }
            return nullable;
        } catch (final RuntimeException unread) {
            return null;
        } finally {
            RelationShapeOnly.end(previous);
        }
    }

    /**
     * Whether every row of a column holds one value that is never NULL.
     *
     * @param owner  the relation the column belongs to; only a catalog table, or a copy of one, has stored rows
     * @param column the column's name
     * @return false where the rows cannot be read, the table is empty or the column's family keeps no statistic
     */
    public boolean holdsOneValue(final Table owner, final String column) {
        final String key = read(owner, column);
        return key != null && Boolean.TRUE.equals(oneValue.get(key));
    }

    /**
     * Whether a column has rows and every one of them is NULL: one value too, the NULL, where a NULL counts as one.
     *
     * @param owner  the relation the column belongs to
     * @param column the column's name
     * @return false where the rows cannot be read, the table is empty or the column's family keeps no statistic
     */
    public boolean holdsOnlyNulls(final Table owner, final String column) {
        final String key = read(owner, column);
        return key != null && Boolean.TRUE.equals(onlyNulls.get(key));
    }

    /**
     * The one value every row of a column holds.
     *
     * @param owner  the relation the column belongs to
     * @param column the column's name
     * @return the value, or null where the rows hold no one value that is never NULL (see {@link #holdsOneValue})
     */
    Object oneValueOf(final Table owner, final String column) {
        final String key = read(owner, column);
        return key != null && Boolean.TRUE.equals(oneValue.get(key)) ? firstValues.get(key) : null;
    }

    /**
     * The least and the greatest text a column holds, by code point.
     *
     * @return the two bounds, or null where the column is no uncollated text column, holds no text or cannot be read
     */
    String[] textRange(final Table owner, final String column) {
        final String key = read(owner, column);
        return key == null ? null : textRanges.get(key);
    }

    /**
     * The least and the greatest value a column of whole numbers holds, NULLs left out.
     *
     * @param owner  the table
     * @param column the column
     * @return the two values, or null where the rows cannot be read, hold no value or hold one that is no whole number
     */
    BigInteger[] wholeRange(final Table owner, final String column) {
        final String key = read(owner, column);
        if (key == null || owner.residentSource().getColumn(column).isVirtual()) {
            return null;
        }
        BigInteger[] range = wholeRanges.get(key);
        if (range == null) {
            range = new BigInteger[0];
            final Table stored = owner.residentSource();
            final int index = stored.getColumnIndex(stored.getColumn(column).getName());
            for (final Row row : executor.statisticsRowsFor(stored)) {
                final Object value = index < row.size() ? row.getValue(index) : null;
                if (value == null) {
                    continue;
                }
                final BigInteger whole = wholeOf(value);
                if (whole == null) {
                    range = new BigInteger[0];
                    break;
                }
                range = range.length == 0 ? new BigInteger[] {whole, whole}
                    : new BigInteger[] {range[0].min(whole), range[1].max(whole)};
            }
            wholeRanges.put(key, range);
        }
        return range.length == 0 ? null : range;
    }

    /** A value as the whole number it is, or null for any other value. */
    private static BigInteger wholeOf(final Object value) {
        if (value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte) {
            return BigInteger.valueOf(((Number) value).longValue());
        }
        if (value instanceof BigInteger) {
            return (BigInteger) value;
        }
        if (value instanceof BigDecimal) {
            final BigDecimal number = ((BigDecimal) value).stripTrailingZeros();
            return number.scale() <= 0 ? number.toBigIntegerExact() : null;
        }
        return null;
    }

    /**
     * Whether some row of a column is NULL, of the rows as the reader is handed them.
     *
     * @return the answer, or null where the rows cannot be read
     */
    Boolean holdsNull(final Table owner, final String column) {
        final String key = read(owner, column);
        if (key != null) {
            return nulls.get(key);
        }
        final Table stored = owner == null ? null : owner.residentSource();
        if (stored == null || column == null || !stored.hasColumn(column) || stored.getQualifiedName() == null) {
            return null;
        }
        final String asked = stored.getQualifiedName() + "\u0000" + stored.getColumn(column).getName() + "\u0000"
            + versionNumber(stored);
        if (!nullsAsRead.containsKey(asked)) {
            nullsAsRead.put(asked, executor.holdsNullAsRead(stored, column));
        }
        return nullsAsRead.get(asked);
    }

    /** The key a column's summary is kept under once its rows are read, or null where they cannot be read. */
    private String read(final Table owner, final String column) {
        final Table stored = owner == null ? null : owner.residentSource();
        if (stored == null || column == null || !stored.hasColumn(column)) {
            return null;
        }
        final TableColumn declared = stored.getColumn(column);
        // A virtual column's values are computed as the session reads them, so of those a write computed only the
        // NULLs are told, and none beside a masked column its expression may read.
        if (declared.isVirtual() ? !executor.tellsOfRows(stored) || executor.masksAny(stored)
                : !executor.tellsOfColumn(stored, declared.getName())) {
            return null;
        }
        final String key = stored.getQualifiedName() + "\u0000" + declared.getName() + "\u0000" + versionNumber(stored);
        if (nulls.containsKey(key)) {
            return key;
        }
        final int index = stored.getColumnIndex(declared.getName());
        final boolean text = declared.getDataType() instanceof StringType && declared.getCollation() == null
            && !declared.isVirtual();
        final List<Row> rows = executor.statisticsRowsFor(stored);
        boolean holdsNull = false;
        boolean same = !rows.isEmpty() && keepsStatistics(declared.getDataType()) && !declared.isVirtual();
        Object first = null;
        String least = null;
        String greatest = null;
        for (final Row row : rows) {
            final Object value = index < row.size() ? row.getValue(index) : null;
            if (value == null) {
                holdsNull = true;
                same = false;
                continue;
            }
            if (first == null) {
                first = value;
            } else if (same && !sameValue(first, value)) {
                same = false;
            }
            if (text && value instanceof String) {
                final String written = (String) value;
                if (least == null || compareText(written, least) < 0) {
                    least = written;
                }
                if (greatest == null || compareText(written, greatest) > 0) {
                    greatest = written;
                }
            }
        }
        nulls.put(key, Boolean.valueOf(holdsNull));
        oneValue.put(key, Boolean.valueOf(same));
        firstValues.put(key, first);
        onlyNulls.put(key,
            Boolean.valueOf(!rows.isEmpty() && first == null && keepsStatistics(declared.getDataType())));
        if (least != null) {
            textRanges.put(key, new String[] {least, greatest});
        }
        return key;
    }

    /** A number for the version of its rows a table is read at, 0 for the table as it is. */
    private int versionNumber(final Table stored) {
        final RowsAtPoint version = executor.versionOf(stored);
        if (version == null) {
            return 0;
        }
        for (int i = 0; i < versions.size(); i++) {
            if (versions.get(i) == version) {
                return i + 1;
            }
        }
        versions.add(version);
        return versions.size();
    }

    /** Whether the account keeps a column family's least and greatest value: every scalar family but the semi-structured. */
    private static boolean keepsStatistics(final DataType type) {
        return type instanceof NumericType || type instanceof StringType || type instanceof DateTimeType
            || type instanceof BooleanType || type instanceof BinaryType || type instanceof IntervalDayTimeType
            || type instanceof IntervalYearMonthType;
    }

    private static boolean sameValue(final Object first, final Object value) {
        if (first instanceof BigDecimal && value instanceof BigDecimal) {
            return ((BigDecimal) first).compareTo((BigDecimal) value) == 0;
        }
        if (first instanceof DayTimeInterval && value instanceof DayTimeInterval) {
            return ((DayTimeInterval) first).compareTo((DayTimeInterval) value) == 0;
        }
        return first.equals(value);
    }

    /** Two texts in the order of their code points, which is the order of their UTF-8 bytes. */
    static int compareText(final String left, final String right) {
        int i = 0;
        int j = 0;
        while (i < left.length() && j < right.length()) {
            final int a = left.codePointAt(i);
            final int b = right.codePointAt(j);
            if (a != b) {
                return a < b ? -1 : 1;
            }
            i += Character.charCount(a);
            j += Character.charCount(b);
        }
        final boolean leftDone = i >= left.length();
        final boolean rightDone = j >= right.length();
        if (leftDone == rightDone) {
            return 0;
        }
        return leftDone ? -1 : 1;
    }
}
