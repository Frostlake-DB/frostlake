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

import dev.frostlake.functions.table.ValidateFunction;

import org.antlr.v4.runtime.Token;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Which arguments each table function actually takes, and how Snowflake refuses the rest.
 *
 * <p><b>Whether a table function accepts {@code NAME =&gt; value} at all is a property of the FUNCTION,
 * not of table functions in general.</b> FLATTEN takes five named arguments; SPLIT_TO_TABLE takes none
 * and answers {@code invalid argument for function [SPLIT_TO_TABLE] unexpected argument [STRING] at
 * position 1,} for the very spelling its parameters are documented under; GENERATOR sits at the other
 * extreme and silently IGNORES anything it does not recognise, positional arguments included. So each
 * function's surface is listed here from measurement, and a function with no entry is left alone.
 *
 * <p>All of these are COMPILE-time refusals on live, raised before a row is read, and all but one carry
 * the position of the function name.
 */
public final class TableFunctionArguments {

    private static final String FLATTEN = "FLATTEN";
    private static final String SPLIT_TO_TABLE = "SPLIT_TO_TABLE";
    private static final String STRTOK_SPLIT_TO_TABLE = "STRTOK_SPLIT_TO_TABLE";
    private static final String TO_QUERY = "TO_QUERY";
    private static final String QUERY_HISTORY = "QUERY_HISTORY";
    private static final String TASK_HISTORY = "TASK_HISTORY";
    private static final String TAG_REFERENCES = "TAG_REFERENCES";
    private static final String TAG_REFERENCES_ALL_COLUMNS = "TAG_REFERENCES_ALL_COLUMNS";
    private static final String DATA_METRIC_FUNCTION_REFERENCES = "DATA_METRIC_FUNCTION_REFERENCES";
    private static final String ALERT_HISTORY = "ALERT_HISTORY";
    private static final String COPY_HISTORY = "COPY_HISTORY";
    private static final String GENERATOR = "GENERATOR";
    private static final String GET_CONTACTS = "GET_CONTACTS";
    private static final String CURRENT_TASK_GRAPHS = "CURRENT_TASK_GRAPHS";
    private static final String COMPLETE_TASK_GRAPHS = "COMPLETE_TASK_GRAPHS";
    private static final String DYNAMIC_TABLE_REFRESH_HISTORY = "DYNAMIC_TABLE_REFRESH_HISTORY";

    /** The database and the schema the SNOWFLAKE.CORE-only functions must be qualified with. */
    private static final String SNOWFLAKE = "SNOWFLAKE";
    private static final String CORE = "CORE";

    /** The table functions that exist ONLY as SNOWFLAKE.CORE's. */
    private static final Set<String> SNOWFLAKE_CORE_ONLY = new HashSet<>(Arrays.asList(GET_CONTACTS));

    /** The schema the INFORMATION_SCHEMA-only functions must be qualified with. */
    private static final String INFORMATION_SCHEMA = "INFORMATION_SCHEMA";

    /**
     * The functions that exist ONLY under INFORMATION_SCHEMA. Their bare names resolve to nothing —
     * {@code TABLE(QUERY_HISTORY(…))} is {@code Invalid identifier QUERY_HISTORY} — while both
     * {@code INFORMATION_SCHEMA.QUERY_HISTORY} and {@code <db>.INFORMATION_SCHEMA.QUERY_HISTORY} run.
     */
    private static final Set<String> INFORMATION_SCHEMA_ONLY =
        new HashSet<>(Arrays.asList(QUERY_HISTORY, "QUERY_HISTORY_BY_SESSION", "QUERY_HISTORY_BY_USER",
            "QUERY_HISTORY_BY_WAREHOUSE", TASK_HISTORY, TAG_REFERENCES, "TAG_REFERENCES_ALL_COLUMNS",
            ALERT_HISTORY, COPY_HISTORY, "TASK_DEPENDENTS",
            CURRENT_TASK_GRAPHS, COMPLETE_TASK_GRAPHS, "SERVERLESS_TASK_HISTORY",
            DYNAMIC_TABLE_REFRESH_HISTORY, "POLICY_REFERENCES", DATA_METRIC_FUNCTION_REFERENCES));

    /**
     * How live NAMES a positional parameter, by function. Most report the 1-based position
     * ({@code for parameter '1'}); the history functions report the parameter's own name instead, so
     * {@code QUERY_HISTORY(2)} blames {@code 'END_TIME_RANGE_START'}. Only the leading parameter of
     * each is listed — it is the one measured, and an unlisted position is left unchecked.
     */
    private static final Map<String, List<String>> POSITIONAL_PARAMETER_NAMES = new HashMap<>();

    /** FLATTEN's parameters, in the order its positional form fills them. */
    private static final List<String> FLATTEN_PARAMETERS =
        Arrays.asList("INPUT", "PATH", "OUTER", "RECURSIVE", "MODE");

    /** The named arguments each measured function accepts. An empty list means "none at all". */
    private static final Map<String, List<String>> ACCEPTED_NAMES = new HashMap<>();

    /** The type each measured parameter takes, by function then parameter name. */
    private static final Map<String, Map<String, TableFunctionParameterKind>> PARAMETER_KINDS =
        new HashMap<>();

    /**
     * The parameter each function's FIRST positional argument fills. It is not always INPUT:
     * TO_QUERY's is SQL, and {@code TO_QUERY(INPUT => …)} is refused for naming a parameter that does
     * not exist.
     */
    private static final Map<String, String> FIRST_POSITIONAL_PARAMETER = new HashMap<>();

    /** The parameter a call must supply, by name or positionally. */
    private static final Map<String, String> REQUIRED_PARAMETER = new HashMap<>();

    static {
        ACCEPTED_NAMES.put(FLATTEN, FLATTEN_PARAMETERS);
        ACCEPTED_NAMES.put(SPLIT_TO_TABLE, new ArrayList<String>());
        ACCEPTED_NAMES.put(STRTOK_SPLIT_TO_TABLE, new ArrayList<String>());
        ACCEPTED_NAMES.put(InferSchemaArguments.FUNCTION, InferSchemaArguments.PARAMETERS);
        // CURRENT_TASK_GRAPHS takes its two documented arguments by name and no other.
        ACCEPTED_NAMES.put(CURRENT_TASK_GRAPHS, Arrays.asList("RESULT_LIMIT", "ROOT_TASK_NAME"));
        // The history listings take their documented arguments by name and no other.
        ACCEPTED_NAMES.put(TASK_HISTORY, Arrays.asList("SCHEDULED_TIME_RANGE_START", "SCHEDULED_TIME_RANGE_END",
            "RESULT_LIMIT", "TASK_NAME", "ERROR_ONLY", "ROOT_TASK_ID"));
        ACCEPTED_NAMES.put(QUERY_HISTORY, Arrays.asList("END_TIME_RANGE_START", "END_TIME_RANGE_END",
            "RESULT_LIMIT", "INCLUDE_CLIENT_GENERATED_STATEMENT"));
        ACCEPTED_NAMES.put(ALERT_HISTORY, Arrays.asList("SCHEDULED_TIME_RANGE_START", "SCHEDULED_TIME_RANGE_END",
            "RESULT_LIMIT", "ALERT_NAME"));
        ACCEPTED_NAMES.put(COMPLETE_TASK_GRAPHS, Arrays.asList("RESULT_LIMIT", "ROOT_TASK_NAME", "ERROR_ONLY"));
        ACCEPTED_NAMES.put(DYNAMIC_TABLE_REFRESH_HISTORY, Arrays.asList("DATA_TIMESTAMP_START",
            "DATA_TIMESTAMP_END", "RESULT_LIMIT", "NAME", "NAME_PREFIX", "ERROR_ONLY"));
        // TO_QUERY is deliberately absent: beyond SQL it takes ARBITRARY names, which bind to the
        // :name placeholders inside the text, so there is no list to check against.

        FIRST_POSITIONAL_PARAMETER.put(FLATTEN, "INPUT");
        FIRST_POSITIONAL_PARAMETER.put(TO_QUERY, "SQL");
        FIRST_POSITIONAL_PARAMETER.put(ValidateFunction.NAME, "TABLE_NAME");

        REQUIRED_PARAMETER.put(FLATTEN, "INPUT");
        REQUIRED_PARAMETER.put(TO_QUERY, "SQL");

        final Map<String, TableFunctionParameterKind> flatten = new HashMap<>();
        flatten.put("INPUT", TableFunctionParameterKind.SEMI_STRUCTURED);
        flatten.put("PATH", TableFunctionParameterKind.STRING);
        flatten.put("OUTER", TableFunctionParameterKind.BOOLEAN);
        flatten.put("RECURSIVE", TableFunctionParameterKind.BOOLEAN);
        flatten.put("MODE", TableFunctionParameterKind.STRING);
        PARAMETER_KINDS.put(FLATTEN, flatten);

        final Map<String, TableFunctionParameterKind> splitToTable = new HashMap<>();
        splitToTable.put("1", TableFunctionParameterKind.STRING);
        splitToTable.put("2", TableFunctionParameterKind.STRING);
        PARAMETER_KINDS.put(SPLIT_TO_TABLE, splitToTable);

        // The tokenizing sibling takes the same two texts, the second one a SET of delimiter characters.
        final Map<String, TableFunctionParameterKind> strtokSplitToTable = new HashMap<>();
        strtokSplitToTable.put("1", TableFunctionParameterKind.STRING);
        strtokSplitToTable.put("2", TableFunctionParameterKind.STRING);
        PARAMETER_KINDS.put(STRTOK_SPLIT_TO_TABLE, strtokSplitToTable);

        POSITIONAL_PARAMETER_NAMES.put(QUERY_HISTORY, Arrays.asList("END_TIME_RANGE_START"));
        POSITIONAL_PARAMETER_NAMES.put(TASK_HISTORY, Arrays.asList("SCHEDULED_TIME_RANGE_START"));
        POSITIONAL_PARAMETER_NAMES.put(ALERT_HISTORY, Arrays.asList("SCHEDULED_TIME_RANGE_START"));

        final Map<String, TableFunctionParameterKind> generator = new HashMap<>();
        generator.put("ROWCOUNT", TableFunctionParameterKind.NUMBER);
        generator.put("TIMELIMIT", TableFunctionParameterKind.NUMBER);
        PARAMETER_KINDS.put(GENERATOR, generator);

        // Both arguments of the tag-reference functions are texts, named in a refusal by the parameter.
        final Map<String, TableFunctionParameterKind> tagReferences = new HashMap<>();
        tagReferences.put("OBJECT_NAME", TableFunctionParameterKind.STRING);
        tagReferences.put("DOMAIN", TableFunctionParameterKind.STRING);
        for (final String function : Arrays.asList(TAG_REFERENCES, TAG_REFERENCES_ALL_COLUMNS)) {
            POSITIONAL_PARAMETER_NAMES.put(function, Arrays.asList("OBJECT_NAME", "DOMAIN"));
            PARAMETER_KINDS.put(function, tagReferences);
        }

        // The metric a DATA_METRIC_FUNCTION_REFERENCES call names is a text, and so are its entity and its domain.
        ACCEPTED_NAMES.put(DATA_METRIC_FUNCTION_REFERENCES,
            Arrays.asList("METRIC_NAME", "REF_ENTITY_NAME", "REF_ENTITY_DOMAIN"));
        final Map<String, TableFunctionParameterKind> metricReferences = new HashMap<>();
        metricReferences.put("METRIC_NAME", TableFunctionParameterKind.STRING);
        metricReferences.put("REF_ENTITY_NAME", TableFunctionParameterKind.STRING);
        metricReferences.put("REF_ENTITY_DOMAIN", TableFunctionParameterKind.STRING);
        PARAMETER_KINDS.put(DATA_METRIC_FUNCTION_REFERENCES, metricReferences);
        // One argument written without a name is the metric's, and is told by that name.
        POSITIONAL_PARAMETER_NAMES.put(DATA_METRIC_FUNCTION_REFERENCES, Arrays.asList("METRIC_NAME"));

        final Map<String, TableFunctionParameterKind> queryHistory = new HashMap<>();
        queryHistory.put("END_TIME_RANGE_START", TableFunctionParameterKind.TIMESTAMP);
        PARAMETER_KINDS.put(QUERY_HISTORY, queryHistory);

        final Map<String, TableFunctionParameterKind> taskHistory = new HashMap<>();
        taskHistory.put("SCHEDULED_TIME_RANGE_START", TableFunctionParameterKind.TIMESTAMP);
        PARAMETER_KINDS.put(TASK_HISTORY, taskHistory);

        final Map<String, TableFunctionParameterKind> alertHistory = new HashMap<>();
        alertHistory.put("SCHEDULED_TIME_RANGE_START", TableFunctionParameterKind.TIMESTAMP);
        PARAMETER_KINDS.put(ALERT_HISTORY, alertHistory);

        // COPY_HISTORY's table is a text and its range two timestamps, a positional call filling them in that order.
        final Map<String, TableFunctionParameterKind> copyHistory = new HashMap<>();
        copyHistory.put("TABLE_NAME", TableFunctionParameterKind.STRING);
        copyHistory.put("START_TIME", TableFunctionParameterKind.TIMESTAMP);
        copyHistory.put("END_TIME", TableFunctionParameterKind.TIMESTAMP);
        PARAMETER_KINDS.put(COPY_HISTORY, copyHistory);
        POSITIONAL_PARAMETER_NAMES.put(COPY_HISTORY, Arrays.asList("TABLE_NAME", "START_TIME", "END_TIME"));
    }

    /**
     * Refuse a function that only exists under INFORMATION_SCHEMA when the call did not say so. The
     * qualifier is checked rather than discarded: Frostlake resolved these by their last name part, so
     * a bare {@code QUERY_HISTORY(…)} ran where live answers an invalid identifier. A qualified call
     * is refused with its name as written: {@code Invalid identifier S1.TAG_REFERENCES} (live-verified).
     *
     * @param functionName the function's own name, upper-cased
     * @param written      the name's CANONICAL parts as written (quoted spellings already unwrapped by
     *                     the parse-tree reader), or null for a keyword-named call
     */
    public static void validateQualification(final String functionName, final String[] written) {
        if (SNOWFLAKE_CORE_ONLY.contains(functionName)) {
            requireSnowflakeCore(functionName, written);
            return;
        }
        if (!INFORMATION_SCHEMA_ONLY.contains(functionName)) {
            return;
        }
        final String schemaQualifier = written == null || written.length < 2 ? "" : written[written.length - 2];
        if (!INFORMATION_SCHEMA.equalsIgnoreCase(schemaQualifier)) {
            throw new RuntimeException(SqlCompilationError.of("Invalid identifier " + spelledName(functionName,
                written)));
        }
    }

    /**
     * Refuse a function of SNOWFLAKE.CORE called by any other name as a table function no one declared: unqualified
     * or under INFORMATION_SCHEMA {@code Unknown table function NOSUCH.INFORMATION_SCHEMA.GET_CONTACTS}, under any
     * other schema {@code Unknown user-defined table function PUBLIC.GET_CONTACTS} (live-verified).
     */
    private static void requireSnowflakeCore(final String functionName, final String[] written) {
        if (written != null && written.length == 3 && SNOWFLAKE.equals(written[0]) && CORE.equals(written[1])) {
            return;
        }
        if (written == null || written.length < 2) {
            throw new RuntimeException(SqlCompilationError.of("Unknown table function "
                + SqlIdentifiers.spellCanonical(functionName)));
        }
        throw new RuntimeException(SqlCompilationError.of((INFORMATION_SCHEMA.equals(written[written.length - 2])
            ? "Unknown table function " : "Unknown user-defined table function ") + spelledName(functionName, written)));
    }

    /**
     * @param functionName the function's own name, upper-cased
     * @return whether it is one of the functions that exist only under INFORMATION_SCHEMA
     */
    public static boolean livesInInformationSchema(final String functionName) {
        return INFORMATION_SCHEMA_ONLY.contains(functionName);
    }

    /**
     * A table function's name as an {@code Invalid identifier} refusal spells it: each written part as its
     * reference resolves, a quoted one in its quotes, or the function's own name for an unqualified call.
     *
     * @param functionName the function's own name, upper-cased
     * @param written      the name's canonical parts as written, or null
     * @return the spelling
     */
    public static String spelledName(final String functionName, final String[] written) {
        if (written == null || written.length < 2) {
            return functionName;
        }
        final StringBuilder spelled = new StringBuilder();
        for (final String part : written) {
            spelled.append(spelled.length() > 0 ? "." : "").append(SqlIdentifiers.spellCanonical(part));
        }
        return spelled.toString();
    }

    private TableFunctionArguments() {
    }

    /**
     * Refuse a named argument the function does not take, and a required one the call never supplied.
     *
     * @param functionName the function as written, unqualified and upper-cased
     * @param nameToken    the function-name token, whose position the refusal reports
     * @param namesInOrder one entry per argument in call order — the name as written and upper-cased,
     *                     or null where the argument was passed positionally
     */
    public static void validateNames(final String functionName, final Token nameToken, final boolean qualified,
                                     final List<String> namesInOrder) {
        final List<String> accepted = ACCEPTED_NAMES.get(functionName);
        if (accepted != null) {
            for (int i = 0; i < namesInOrder.size(); i++) {
                final String written = namesInOrder.get(i);
                // A quoted name matches no parameter, whatever it spells: FLATTEN("INPUT" => …) is refused.
                if (written != null && !accepted.contains(written)) {
                    final String shown = shown(functionName, nameToken, qualified);
                    throw new RuntimeException(at(nameToken, "invalid argument for function ["
                        + shown + "] unexpected argument [" + written + "] at position "
                        + (i + 1) + ","));
                }
            }
        }
        final String required = REQUIRED_PARAMETER.get(functionName);
        if (required != null && !namesInOrder.isEmpty() && !supplies(namesInOrder, required)) {
            throw new RuntimeException(at(nameToken, "missing required argument [" + required + "] for function ["
                + shown(functionName, nameToken, qualified) + "]"));
        }
    }

    /**
     * COPY_HISTORY takes its table and its start time, by name or position: a call that gives fewer arguments is
     * refused for the count, and a table given as NULL as missing, each naming the call as {@link #shown} does;
     * TO_QUERY's text given as {@code SQL => NULL} is missing too (live-verified).
     *
     * @param functionName  the function, unqualified and upper-cased
     * @param nameToken     the first token of the call's name, whose position the refusal reports
     * @param namesInOrder  each argument's name as written and upper-cased, null for a positional one
     * @param argumentTexts each argument's text as written
     */
    public static void validateRequiredArguments(final String functionName, final Token nameToken,
                                                 final boolean qualified, final List<String> namesInOrder,
                                                 final List<String> argumentTexts) {
        if (TO_QUERY.equals(functionName)) {
            // TO_QUERY's text given as NULL by its name is missing; a NULL given positionally is no string.
            for (int i = 0; i < namesInOrder.size(); i++) {
                if ("SQL".equals(namesInOrder.get(i)) && "NULL".equalsIgnoreCase(argumentTexts.get(i).trim())) {
                    throw new RuntimeException(at(nameToken, "missing required argument [SQL] for function ["
                        + shown(functionName, nameToken, qualified) + "]"));
                }
            }
            return;
        }
        if (!COPY_HISTORY.equals(functionName)) {
            return;
        }
        final String shown = shown(functionName, nameToken, qualified);
        if (namesInOrder.size() < 2) {
            throw new RuntimeException(at(nameToken, "not enough arguments for function [" + shown + "], expected 2,"
                + " got " + namesInOrder.size()));
        }
        for (int i = 0; i < namesInOrder.size(); i++) {
            final String name = namesInOrder.get(i) != null ? unquoted(namesInOrder.get(i))
                : nameOfPositional(functionName, i);
            if ("TABLE_NAME".equals(name) && "NULL".equalsIgnoreCase(argumentTexts.get(i).trim())) {
                throw new RuntimeException(at(nameToken, "missing required argument [TABLE_NAME] for function ["
                    + shown + "]"));
            }
        }
    }

    /**
     * How an argument refusal names a table function: an unqualified call by its name as written, whatever its case
     * and quotes - {@code [flatten]}, {@code ["FLATTEN"]} - and a qualified one by the function's own name,
     * {@code [FLATTEN]}, {@code [COPY_HISTORY]} for {@code information_schema.copy_history} (live-verified).
     */
    private static String shown(final String functionName, final Token nameToken, final boolean qualified) {
        return qualified ? functionName : nameToken.getText();
    }

    /**
     * Refuse a call whose positional argument count the function does not accept.
     *
     * <p>SPLIT_TO_TABLE takes exactly two, and live spells the three refusals three different ways —
     * including, for the one-argument call, a message that names the internal SPLIT rewrite the
     * arguments were folded into ({@code [SPLIT('a,b' AS "1")]}) and carries no position at all. The
     * rewritten call renders a literal argument exactly as written, which is the shape this reproduces.
     *
     * @param argumentTexts the source text of each positional argument, in order
     */
    public static void validateArity(final String functionName, final Token nameToken, final boolean qualified,
                                     final List<String> argumentTexts) {
        if (TO_QUERY.equals(functionName) && argumentTexts.isEmpty()) {
            throw new RuntimeException(at(nameToken, "not enough arguments for function ["
                + shown(functionName, nameToken, qualified) + "], expected 1, got 0"));
        }
        if (TO_QUERY.equals(functionName) && argumentTexts.size() == 1
                && "NULL".equalsIgnoreCase(argumentTexts.get(0).trim())) {
            // The bare word NULL written for the text is no text at all: the argument is missing (live-verified).
            throw new RuntimeException(at(nameToken,
                "missing required argument [" + REQUIRED_PARAMETER.get(TO_QUERY) + "] for function ["
                    + shown(functionName, nameToken, qualified) + "]"));
        }
        if ((TAG_REFERENCES.equals(functionName) || TAG_REFERENCES_ALL_COLUMNS.equals(functionName))
                && argumentTexts.size() > 2) {
            throw new RuntimeException(at(nameToken, "too many arguments for function ["
                + shown(functionName, nameToken, qualified) + "] expected 2, got " + argumentTexts.size()));
        }
        if (GET_CONTACTS.equals(functionName) && argumentTexts.size() > 3) {
            // The object, its domain and a contact are all a call takes.
            throw new RuntimeException(at(nameToken, "too many arguments for function ["
                + shown(functionName, nameToken, qualified) + "] expected 3, got " + argumentTexts.size()));
        }
        final int given = argumentTexts.size();
        if (FLATTEN.equals(functionName)) {
            // FLATTEN takes its input and up to four more by position (live-verified).
            if (given == 0) {
                throw new RuntimeException(at(nameToken, "not enough arguments for function ["
                    + shown(functionName, nameToken, qualified) + "], expected 1, got 0"));
            }
            if (given > FLATTEN_PARAMETERS.size()) {
                throw new RuntimeException(at(nameToken, "too many arguments for function ["
                    + shown(functionName, nameToken, qualified) + "] expected " + FLATTEN_PARAMETERS.size() + ", got " + given));
            }
            return;
        }
        if (!SPLIT_TO_TABLE.equals(functionName)) {
            return;
        }
        if (given == 0) {
            throw new RuntimeException(at(nameToken, "not enough arguments for function ["
                + shown(functionName, nameToken, qualified) + "], expected 1, got 0"));
        }
        if (given == 1) {
            throw new RuntimeException(SqlCompilationError.at(0, -1, "not enough arguments for function"
                + " [SPLIT(" + argumentTexts.get(0) + " AS \"1\")], expected 2, got 1"));
        }
        if (given > 2) {
            throw new RuntimeException(at(nameToken, "too many arguments for function ["
                + shown(functionName, nameToken, qualified) + "] expected 2, got " + given));
        }
    }

    /**
     * The order a call's arguments are judged in: as written, or — for DATA_METRIC_FUNCTION_REFERENCES, whose entity
     * is judged before its domain wherever each is written — in the order the function declares them
     * (live-verified).
     *
     * @param functionName the function
     * @param namesInOrder the arguments' names as written, upper-cased, null for a positional one
     * @return the arguments' indexes, in the order to judge them
     */
    public static List<Integer> judgingOrder(final String functionName, final List<String> namesInOrder) {
        final List<Integer> order = new ArrayList<>();
        final List<String> declared = DATA_METRIC_FUNCTION_REFERENCES.equals(functionName)
            ? ACCEPTED_NAMES.get(functionName) : null;
        if (declared != null) {
            for (final String name : declared) {
                for (int i = 0; i < namesInOrder.size(); i++) {
                    if (namesInOrder.get(i) != null && name.equals(unquoted(namesInOrder.get(i)))) {
                        order.add(Integer.valueOf(i));
                    }
                }
            }
        }
        for (int i = 0; i < namesInOrder.size(); i++) {
            if (!order.contains(Integer.valueOf(i))) {
                order.add(Integer.valueOf(i));
            }
        }
        return order;
    }

    /** The type a named parameter takes, or null when the function's surface has not been measured. */
    public static TableFunctionParameterKind kindOfNamed(final String functionName, final String parameterName) {
        final Map<String, TableFunctionParameterKind> kinds = PARAMETER_KINDS.get(functionName);
        return kinds == null ? null : kinds.get(unquoted(parameterName));
    }

    /**
     * The type the {@code index}-th positional argument takes (0-based). Live names such a parameter by
     * its POSITION rather than its name — {@code FLATTEN('[1,2,3]')} is
     * {@code invalid type [VARCHAR(7)] for parameter '1'} — which is what {@link #nameOfPositional}
     * spells, while the type rule itself is the named parameter's.
     */
    public static TableFunctionParameterKind kindOfPositional(final String functionName, final int index) {
        if (FLATTEN.equals(functionName)) {
            return index < FLATTEN_PARAMETERS.size()
                ? kindOfNamed(functionName, FLATTEN_PARAMETERS.get(index)) : null;
        }
        return kindOfNamed(functionName, nameOfPositional(functionName, index));
    }

    /**
     * How live names a positional parameter in a type refusal — its 1-based position for most
     * functions, but the parameter's own name for the ones that spell it out.
     */
    public static String nameOfPositional(final String functionName, final int index) {
        final List<String> names = POSITIONAL_PARAMETER_NAMES.get(functionName);
        return names != null && index < names.size() ? names.get(index) : String.valueOf(index + 1);
    }

    /**
     * The parameter of FLATTEN a positional argument fills at its place among every argument the call writes: INPUT,
     * PATH, OUTER, RECURSIVE and MODE in turn.
     *
     * @param index the argument's place, from 0
     * @return the parameter, or null past the last one
     */
    public static String flattenParameterAt(final int index) {
        return index < FLATTEN_PARAMETERS.size() ? FLATTEN_PARAMETERS.get(index) : null;
    }

    /** @return how many parameters FLATTEN takes */
    public static int flattenParameterCount() {
        return FLATTEN_PARAMETERS.size();
    }

    /**
     * The parameter a leading positional argument fills. INPUT for most, but not all — TO_QUERY's
     * first parameter is SQL, so a call naming it INPUT is missing its required argument.
     */
    public static String firstPositionalParameter(final String functionName) {
        final String named = FIRST_POSITIONAL_PARAMETER.get(functionName);
        return named == null ? "INPUT" : named;
    }

    /** A required parameter may arrive by name or as the leading positional argument. */
    private static boolean supplies(final List<String> namesInOrder, final String required) {
        for (final String written : namesInOrder) {
            if (written == null || required.equals(unquoted(written))) {
                return true;
            }
        }
        return false;
    }

    /**
     * A quoted argument name without its quotes. The refusal of one keeps them ({@code ["STRING"]}), and live
     * upper-cases either spelling.
     */
    private static String unquoted(final String written) {
        return written.length() > 1 && written.startsWith("\"") && written.endsWith("\"")
            ? written.substring(1, written.length() - 1) : written;
    }

    private static String at(final Token nameToken, final String detail) {
        return SqlCompilationError.at(nameToken.getLine(), nameToken.getCharPositionInLine(), detail);
    }
}
