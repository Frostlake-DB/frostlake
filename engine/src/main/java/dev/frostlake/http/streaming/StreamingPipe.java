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

import dev.frostlake.executor.ParseTreeText;
import dev.frostlake.executor.QueryExecutor;
import dev.frostlake.executor.copy.StreamedBatch;
import dev.frostlake.executor.copy.StreamingDataSource;
import dev.frostlake.functions.scalar.semistructured.ParseJson;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The pipe a channel writes through, as one request finds it: either a table's default pipe, {@code
 * <TABLE>-STREAMING}, which no pipe object stands for and which loads each row's keys into the columns of the same
 * name, whatever their case, without transforming them; or a pipe created over {@code TABLE(DATA_SOURCE(TYPE =>
 * 'STREAMING'))}, whose SELECT is applied to each row, the row being its {@code $1}.
 *
 * <p>Either way a batch is loaded by an {@code INSERT … SELECT … FROM TABLE(DATA_SOURCE(TYPE => 'STREAMING'))}:
 * the source a pipe's own COPY names, which stands for the batch's rows while the statement runs (see
 * {@link StreamedBatch}). The rows are handed to the engine as values, each the VARIANT PARSE_JSON reads its JSON
 * object as, so the statement is the same short text for every batch of a pipe, a value is converted to its
 * column's type by the engine's own rules for a VARIANT, and a row the conversion refuses fails the statement
 * that carries it.
 */
public final class StreamingPipe {

    /** What the rows of a batch are read from: the streaming source, one VARIANT column, a row a row. */
    private static final String SOURCE = "TABLE(DATA_SOURCE(TYPE => 'STREAMING'))";
    private static final ParseJson PARSE_JSON = new ParseJson();

    private final String database;
    private final String schema;
    private final String name;
    /** A default pipe's table, as the catalog spells it; null for a pipe of its own. */
    private final String table;
    private final List<StreamingColumn> columns = new ArrayList<>();
    private final Map<String, StreamingColumn> byExactName = new HashMap<>();
    private final Map<String, StreamingColumn> byFoldedName = new HashMap<>();
    /** A pipe's own load up to its source: {@code INSERT INTO t (c, …) SELECT … FROM }. */
    private final String namedHead;
    /** What a pipe of its own calls its source, or null. */
    private final String sourceAlias;

    private StreamingPipe(final String database, final String schema, final String name, final String table,
                          final String namedHead, final String sourceAlias) {
        this.database = database;
        this.schema = schema;
        this.name = name;
        this.table = table;
        this.namedHead = namedHead;
        this.sourceAlias = sourceAlias;
    }

    /**
     * Finds a pipe by the names a request gives: the pipe object of that name where the schema holds one, else the
     * default pipe of the table the name is made from.
     *
     * @param sql      the request's statements
     * @param database the database, as the catalog spells it
     * @param schema   the schema
     * @param pipe     the pipe
     * @return the pipe
     * @throws StreamingRefusal where no such pipe is there for the request's role
     */
    public static StreamingPipe resolve(final StreamingSql sql, final String database, final String schema,
                                        final String pipe) {
        final String place = StreamingNames.quoted(database) + "." + StreamingNames.quoted(schema) + ".";
        final String spelled = database + "." + schema + "." + pipe;
        // A listing, not a description: a description of a pipe that is not there is a failed statement, and a
        // table's default pipe is never there.
        ResultSet listed = null;
        try {
            listed = sql.run("SHOW PIPES LIKE " + StreamingNames.literal(pipe) + " IN SCHEMA "
                + StreamingNames.quoted(database) + "." + StreamingNames.quoted(schema));
        } catch (final StreamingStatementFailure missing) {
            // The schema is not there for the role: neither is a pipe or a table in it.
        }
        if (listed != null) {
            final int nameAt = listed.getColumnIndex("name");
            final int definitionAt = listed.getColumnIndex("definition");
            for (final Row one : listed.getRows()) {
                // The listing matches a pattern, whatever the case: the pipe is the one spelled exactly so.
                if (nameAt >= 0 && definitionAt >= 0 && pipe.equals(String.valueOf(one.getValue(nameAt)))) {
                    final Object text = one.getValue(definitionAt);
                    return named(database, schema, pipe, text == null ? "" : text.toString());
                }
            }
        }
        final String table = StreamingNames.defaultPipeTable(pipe);
        if (table == null) {
            throw new StreamingRefusal(404, StreamingRefusal.NO_PIPE,
                "Pipe '" + spelled + "' does not exist or not authorized.");
        }
        final ResultSet tableColumns;
        try {
            tableColumns = sql.run("DESCRIBE TABLE " + place + StreamingNames.quoted(table));
        } catch (final StreamingStatementFailure missing) {
            throw new StreamingRefusal(404, StreamingRefusal.NO_TABLE,
                "Table '" + database + "." + schema + "." + table + "' does not exist or not authorized.");
        }
        final StreamingPipe found = new StreamingPipe(database, schema, pipe, table, null, null);
        final int nameAt = tableColumns.getColumnIndex("name");
        final int typeAt = tableColumns.getColumnIndex("type");
        final int kindAt = tableColumns.getColumnIndex("kind");
        final int defaultAt = tableColumns.getColumnIndex("default");
        for (final Row column : tableColumns.getRows()) {
            if (kindAt >= 0 && !"COLUMN".equals(String.valueOf(column.getValue(kindAt)))) {
                // A virtual column is computed, never loaded.
                continue;
            }
            final Object columnDefault = defaultAt < 0 ? null : column.getValue(defaultAt);
            found.add(new StreamingColumn(String.valueOf(column.getValue(nameAt)),
                String.valueOf(column.getValue(typeAt)),
                columnDefault != null && !columnDefault.toString().isEmpty()));
        }
        return found;
    }

    /** A pipe of its own, read from its definition: the COPY's target, its column list and its projection. */
    private static StreamingPipe named(final String database, final String schema, final String pipe,
                                       final String definition) {
        final FrostlakeParser.CopyIntoStatementContext copy = StreamingDataSource.loadIn(
            QueryExecutor.parsed(definition));
        final FrostlakeParser.StreamingDataSourceContext source = StreamingDataSource.of(copy);
        if (source == null) {
            throw new StreamingRefusal(400, "ERR_PIPE_NOT_STREAMING", "Pipe '" + database + "." + schema + "."
                + pipe + "' does not load from TABLE(DATA_SOURCE(TYPE => 'STREAMING')).");
        }
        final StringBuilder head = new StringBuilder("INSERT INTO ");
        head.append(ParseTreeText.getOriginalText(copy.objectName() != null ? copy.objectName()
            : copy.openedIdentifierReference()));
        FrostlakeParser.CopyTransformationContext transformation = null;
        for (final FrostlakeParser.CopyIntoTableClauseContext clause : copy.copyIntoTableClause()) {
            if (clause.identifierList() != null) {
                head.append(" (").append(ParseTreeText.getOriginalText(clause.identifierList())).append(')');
            } else if (clause.FROM() != null && clause.copySource() != null
                    && clause.copySource().copyTransformation() != null) {
                transformation = clause.copySource().copyTransformation();
            }
        }
        head.append(" SELECT ");
        final List<FrostlakeParser.CopyTransformItemContext> items = transformation.copyTransformItem();
        for (int i = 0; i < items.size(); i++) {
            head.append(i == 0 ? "" : ", ").append(ParseTreeText.getOriginalText(items.get(i)));
        }
        head.append(" FROM ");
        final String alias = transformation.identifier() == null ? null
            : ParseTreeText.getOriginalText(transformation.identifier());
        return new StreamingPipe(database, schema, pipe, null, head.toString(), alias);
    }

    private void add(final StreamingColumn column) {
        columns.add(column);
        byExactName.put(column.name(), column);
        final String folded = column.name().toUpperCase(Locale.ROOT);
        if (!byFoldedName.containsKey(folded)) {
            byFoldedName.put(folded, column);
        }
    }

    /**
     * Whether a pipe found now is this one in everything a batch's load depends on: its names, its kind, a default
     * pipe's table and that table's columns in their order - names, types, which of them the table fills -, a pipe
     * of its own's target, column list, projection and source alias. Rows read for either load alike through the
     * other, by the same statements.
     *
     * @param other the other pipe
     * @return whether nothing a load reads differs
     */
    public boolean sameAs(final StreamingPipe other) {
        if (!database.equals(other.database) || !schema.equals(other.schema) || !name.equals(other.name)
                || !same(table, other.table) || !same(namedHead, other.namedHead)
                || !same(sourceAlias, other.sourceAlias) || columns.size() != other.columns.size()) {
            return false;
        }
        for (int i = 0; i < columns.size(); i++) {
            if (!columns.get(i).sameAs(other.columns.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean same(final String one, final String other) {
        return one == null ? other == null : one.equals(other);
    }

    /** Whether this is a pipe of its own, with a projection, and not a table's default pipe. */
    public boolean isNamed() {
        return namedHead != null;
    }

    /** The pipe's name, as the catalog spells it. */
    public String name() {
        return name;
    }

    /**
     * The statement that places the session where the pipe's COPY resolves its names: in the pipe's schema. A
     * default pipe names its table in full and needs none.
     *
     * @return the statement, or null
     */
    public String scopeStatement() {
        return isNamed() ? "USE SCHEMA " + StreamingNames.quoted(database) + "." + StreamingNames.quoted(schema)
            : null;
    }

    /**
     * A row of a batch as the pipe loads it. A pipe of its own reads the row as it was sent. A default pipe reads
     * each key as the column of the same name - the same spelling first, else the same name in another case - and
     * leaves out a key no column answers to, as a load matched by column name does.
     *
     * @param sent the row's JSON object
     * @return the row
     */
    public StreamingRow row(final ObjectNode sent) {
        if (isNamed()) {
            return read(sent.toString(), "");
        }
        final ObjectNode matched = JsonNodeFactory.instance.objectNode();
        for (final Map.Entry<String, JsonNode> field : sent.properties()) {
            StreamingColumn column = byExactName.get(field.getKey());
            if (column == null) {
                column = byFoldedName.get(field.getKey().toUpperCase(Locale.ROOT));
            }
            if (column != null) {
                matched.set(column.name(), field.getValue());
            }
        }
        final StringBuilder shape = new StringBuilder();
        for (final StreamingColumn column : columns) {
            if (column.isDefaulted() && matched.has(column.name())) {
                shape.append(column.name()).append('\u0000');
            }
        }
        return read(matched.toString(), shape.toString());
    }

    /** A row of a shape whose JSON object is read as PARSE_JSON reads the object's text. */
    private static StreamingRow read(final String json, final String shape) {
        final List<Object> arguments = new ArrayList<>(1);
        arguments.add(json);
        return new StreamingRow(PARSE_JSON.evaluate(arguments), json.length(), shape);
    }

    /**
     * The statement that loads rows of one shape, the same for every batch of them: it reads the rows it is run
     * with, and holds none.
     *
     * @param shape the rows' shape
     * @return the INSERT
     */
    public String insert(final String shape) {
        return head(shape) + SOURCE + aliasText();
    }

    /**
     * The load as it runs for no row at all: what the engine refuses it for - a table the role may not write, a
     * projection that no longer compiles - it refuses here, before a row is sent.
     *
     * @return the INSERT, to be run with no row
     */
    public String probe() {
        return insert("");
    }

    private String aliasText() {
        return sourceAlias == null ? "" : " AS " + sourceAlias;
    }

    /** The load up to its source. A default pipe's names every column but a defaulted one the rows leave out. */
    private String head(final String shape) {
        if (isNamed()) {
            return namedHead;
        }
        final StringBuilder names = new StringBuilder();
        final StringBuilder values = new StringBuilder();
        for (final StreamingColumn column : columns) {
            if (column.isDefaulted() && !shape.contains(column.name() + '\u0000')) {
                continue;
            }
            if (names.length() > 0) {
                names.append(", ");
                values.append(", ");
            }
            names.append(StreamingNames.quoted(column.name()));
            values.append(column.valueExpression());
        }
        final String target = StreamingNames.quoted(database) + "." + StreamingNames.quoted(schema) + "."
            + StreamingNames.quoted(table);
        if (names.length() == 0) {
            // Every column is the table's to fill and the rows name none: a load into no column cannot be written.
            throw new StreamingRefusal(400, StreamingRefusal.BAD_REQUEST,
                "Table '" + database + "." + schema + "." + table + "' has no column a row can set.");
        }
        return "INSERT INTO " + target + " (" + names + ") SELECT " + values + " FROM ";
    }
}
