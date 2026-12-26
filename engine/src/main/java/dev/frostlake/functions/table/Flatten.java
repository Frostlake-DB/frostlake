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

package dev.frostlake.functions.table;

import dev.frostlake.executor.QueryMemory;
import dev.frostlake.executor.SqlCompilationError;
import dev.frostlake.functions.TableFunction;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.ResultSetColumn;
import dev.frostlake.storage.Row;
import dev.frostlake.types.LengthlessStringType;
import dev.frostlake.types.NumericType;
import dev.frostlake.types.StringType;
import dev.frostlake.types.VariantType;
import dev.frostlake.values.VariantValue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * FLATTEN — expands semi-structured data into one row per element.
 *
 * <p>Returns SEQ, KEY, PATH, INDEX, VALUE and THIS. <b>INPUT must be VARIANT, OBJECT or ARRAY</b>:
 * Snowflake will not read JSON out of a VARCHAR, and answers
 * {@code invalid type [VARCHAR(7)] for parameter 'INPUT'} for {@code FLATTEN(INPUT => '[1,2,3]')} —
 * {@code PARSE_JSON} is the supported spelling. That refusal, the argument names and the boolean-ness
 * of OUTER / RECURSIVE are all settled while the statement is compiled (see
 * {@code TableFunctionArguments}); what is left here is what a value decides.
 *
 * <p>The measured row rules:
 * <ul>
 *   <li>SEQ numbers the INPUT RECORD, not the element: every row of one call carries the same SEQ,
 *       starting at 1 (see {@link InputRecordSequence}).</li>
 *   <li>Only a container expands. A VARIANT holding a scalar — a string, a number, a JSON null —
 *       contributes NO rows, so {@code FLATTEN(PARSE_JSON('"abc"'))} is empty rather than one row, and
 *       a string that merely LOOKS like JSON is not re-read as JSON.</li>
 *   <li>RECURSIVE descends only through what the MODE emitted. Under {@code MODE => 'ARRAY'} an
 *       object's members are neither emitted nor followed, which is why
 *       {@code FLATTEN(PARSE_JSON('{"arr":[1,2,3]}'), MODE => 'ARRAY', RECURSIVE => TRUE)} is
 *       empty.</li>
 *   <li>PATH is an {@link dev.frostlake.functions.scalar.ExtractionPath} and prefixes the reported path
 *       rather than replacing it: {@code PATH => 'a.b'} reports {@code a.b[0]}. A path that matches
 *       nothing, or matches a scalar, yields no rows; one that cannot be read is refused.</li>
 *   <li>The PATH column spells a member that is no plain name between brackets and quotes:
 *       {@code ['a b'].c[0]}.</li>
 *   <li>OUTER's stand-in row is all NULL. For an empty container it still reports the container as
 *       THIS and an empty PATH; for a scalar or NULL input both are NULL.</li>
 * </ul>
 */
public class Flatten extends TableFunction {

    /** The order the positional form fills FLATTEN's parameters in. */
    private static final String[] POSITIONAL_PARAMETERS = {"INPUT", "PATH", "OUTER", "RECURSIVE", "MODE"};

    public Flatten() {
        super("FLATTEN");
    }

    /**
     * The positional form fills the same five parameters in order — {@code FLATTEN(input, path, outer,
     * recursive, mode)} — and each one it is given counts, so a positional PATH selects a sub-element
     * exactly as the named one does.
     */
    @Override
    public ResultSet execute(final List<Object> positionalArgs) {
        final Map<String, Object> namedArgs = new HashMap<>();
        for (int i = 0; i < positionalArgs.size() && i < POSITIONAL_PARAMETERS.length; i++) {
            namedArgs.put(POSITIONAL_PARAMETERS[i], positionalArgs.get(i));
        }
        return execute(namedArgs);
    }

    @Override
    public ResultSet execute(final Map<String, Object> namedArgs) {
        validateArgs(namedArgs);

        // Get INPUT parameter (required). A present-but-NULL input is NOT an error in Snowflake: NULL is
        // simply not expandable, so the row contributes no output (OUTER => FALSE, the default) or a single
        // all-NULL row (OUTER => TRUE). Only an ABSENT INPUT argument is an error, which validateArgs()
        // above already rejects. Throwing here aborted the WHOLE statement — one NULL in a scanned column
        // killed the query.
        final Object input = namedArgs.get("INPUT");
        final FlattenCall call = FlattenCall.of(namedArgs, getName());

        // Create result columns
        // The output columns' DECLARED types, as the account declares them — SEQ and INDEX
        // NUMBER(38,0), KEY and PATH a VARCHAR the plan spells bare, VALUE and THIS VARIANT — so
        // SYSTEM$TYPEOF, a table built over them and every type-based rule see a type (live-verified).
        final List<ResultSetColumn> columns = columns();

        final List<Row> rows = new ArrayList<>();
        call.rows(input, new FlattenRows() {
            @Override
            public void add(final Long sequence, final String key, final String path, final Long index,
                            final Object value, final VariantValue container) {
                final List<Object> values = new ArrayList<>();
                values.add(sequence);
                values.add(key);
                // An empty path stays EMPTY rather than becoming NULL: the OUTER stand-in row for a container
                // that held nothing is the only row that has one, and live reports '' there.
                values.add(path);
                values.add(index);
                values.add(value);
                values.add(container);
                rows.add(QueryMemory.charge(new Row(values), null));
            }
        });
        return new ResultSet(columns, rows);
    }

    /**
     * What is left once the statement has compiled: the argument NAMES and the missing-INPUT refusal
     * are raised from the parse tree, where they carry a position, so only the MODE value is judged
     * here — live spells it {@code Bad flattening mode 'NOPE' (not 'BOTH', 'ARRAY', or 'OBJECT')}.
     */
    @Override
    public void validateArgs(final Map<String, Object> namedArgs) {
        if (namedArgs.containsKey("MODE")
                && FlattenMode.fromString(namedArgs.get("MODE").toString()) == null) {
            throw new RuntimeException(SqlCompilationError.of("Bad flattening mode '"
                + namedArgs.get("MODE") + "' (not 'BOTH', 'ARRAY', or 'OBJECT')"));
        }
    }

    /** The six columns every FLATTEN answers, whatever it flattens. */
    public static List<ResultSetColumn> columns() {
        final List<ResultSetColumn> columns = new ArrayList<>();
        columns.add(new ResultSetColumn("SEQ", NumericType.INTEGER, null, new NumericType("NUMBER", 38, 0)));
        columns.add(new ResultSetColumn("KEY", StringType.VARCHAR, null, new LengthlessStringType()));
        columns.add(new ResultSetColumn("PATH", StringType.VARCHAR, null, new LengthlessStringType()));
        columns.add(new ResultSetColumn("INDEX", NumericType.INTEGER, null, new NumericType("NUMBER", 38, 0)));
        columns.add(new ResultSetColumn("VALUE", VariantType.VARIANT, null, VariantType.VARIANT));
        columns.add(new ResultSetColumn("THIS", VariantType.VARIANT, null, VariantType.VARIANT));
        return columns;
    }

    @Override
    public List<ResultSetColumn> outputColumns(final Map<String, Object> namedArgs) {
        return columns();
    }
}
