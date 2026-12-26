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
import dev.frostlake.executor.StatementCancellation;
import dev.frostlake.functions.scalar.ExtractionPath;
import dev.frostlake.values.DecfloatTextNode;
import dev.frostlake.values.DecimalOriginNode;
import dev.frostlake.values.TypedScalarNode;
import dev.frostlake.values.UuidTextNode;
import dev.frostlake.values.VariantUndefined;
import dev.frostlake.values.VariantValue;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.StringNode;

import java.util.Map;
import java.util.Set;

/**
 * A FLATTEN call without its INPUT: what PATH, OUTER, RECURSIVE and MODE say, read once, so that a call made
 * for each row of a relation reads them once for all of its rows. {@link #rows} then answers one input; the
 * row rules are those {@link Flatten} documents. One call serves one thread, an input at a time.
 */
public final class FlattenCall {

    private static final ObjectMapper JACKSON = JsonMapper.builder().enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

    /** The paths of the first elements of an array that is the input itself. */
    private static final String[] ELEMENT_PATHS = new String[256];

    static {
        for (int i = 0; i < ELEMENT_PATHS.length; i++) {
            ELEMENT_PATHS[i] = "[" + i + "]";
        }
    }

    // What this thread's calls have done so far: inputs answered, rows answered, paths built (see the accessors).
    private static final ThreadLocal<long[]> COUNTS = new ThreadLocal<long[]>() {
        @Override
        protected long[] initialValue() {
            return new long[3];
        }
    };

    private final ExtractionPath selected;
    private final String pathPrefix;
    private final boolean outer;
    private final boolean recursive;
    private final FlattenMode mode;

    /** The rows answered and the paths built anew while one input is answered. */
    private long answered;
    private long built;

    private FlattenCall(final ExtractionPath selected, final String pathPrefix, final boolean outer,
                        final boolean recursive, final FlattenMode mode) {
        this.selected = selected;
        this.pathPrefix = pathPrefix;
        this.outer = outer;
        this.recursive = recursive;
        this.mode = mode;
    }

    /**
     * Reads a call's arguments beside its INPUT.
     *
     * @param namedArgs    the arguments by parameter; INPUT is not read
     * @param functionName the function's name, for a refusal
     * @return the call
     */
    public static FlattenCall of(final Map<String, Object> namedArgs, final String functionName) {
        // A NULL path is no path, as an empty one is (live-verified).
        final String path = namedArgs.get("PATH") != null ? namedArgs.get("PATH").toString() : null;
        final boolean outer = namedArgs.containsKey("OUTER") &&
                       Boolean.parseBoolean(namedArgs.get("OUTER").toString());
        final boolean recursive = namedArgs.containsKey("RECURSIVE") &&
                           Boolean.parseBoolean(namedArgs.get("RECURSIVE").toString());
        final FlattenMode mode = namedArgs.containsKey("MODE")
                ? FlattenMode.fromString(namedArgs.get("MODE").toString()) : FlattenMode.BOTH;
        // The path also PREFIXES every reported path, in the spelling the PATH column gives every path rather
        // than the one it was written in — live answers "a.b[0]" for PATH => 'a.b' and for PATH => 'a["b"]'
        // alike. A path that cannot be read is refused whatever the input holds.
        ExtractionPath selected = null;
        String pathPrefix = "";
        if (path != null && !path.isEmpty()) {
            selected = ExtractionPath.read(path);
            if (selected == null) {
                throw new RuntimeException(ExtractionPath.malformed(path, functionName));
            }
            pathPrefix = selected.canonical();
        }
        return new FlattenCall(selected, pathPrefix, outer, recursive, mode);
    }

    /**
     * Answers one input.
     *
     * @param input the INPUT's value. A present-but-NULL input is NOT an error in Snowflake: NULL is simply not
     *              expandable, so it contributes no row (OUTER => FALSE, the default) or a single all-NULL row
     *              (OUTER => TRUE).
     * @param into  where the rows go
     */
    public void rows(final Object input, final FlattenRows into) {
        rows(input, Long.valueOf(InputRecordSequence.current()), into);
    }

    /**
     * Answers one input for a caller that numbers the input records itself.
     *
     * @param input    the INPUT's value
     * @param sequence SEQ: the number of the input record, the same for every row of one call
     * @param into     where the rows go
     */
    public void rows(final Object input, final Long sequence, final FlattenRows into) {
        built = 0;
        answered = 0;
        // Parse input as JSON (a semi-structured wrapper contributes its CANONICAL text — toString
        // renders XML-shaped variants as XML text, which is not parseable JSON)
        JsonNode jsonInput = parseInput(input);
        if (selected != null) {
            jsonInput = selected.in(jsonInput);
        }

        // Flatten the JSON structure
        final boolean expandable = jsonInput != null && (jsonInput.isObject() || jsonInput.isArray());
        // THIS for the container walked first: the input itself when no PATH moved off it, so its own
        // canonical text is reported rather than a re-rendering of the same tree.
        final VariantValue rootThis = !expandable ? null
            : pathPrefix.isEmpty() && input instanceof VariantValue ? (VariantValue) input
            : VariantValue.ofNode(jsonInput);
        if (expandable) {
            flattenElement(jsonInput, pathPrefix, rootThis, into, sequence, recursive);
        }

        // If outer is true and no rows were generated, add a single null row. It reports the container
        // PATH selected as THIS only when that WAS a container that simply held nothing — a scalar, a
        // NULL, and a path that matched nothing all leave THIS and PATH null too.
        if (outer && answered == 0) {
            answered++;
            into.add(sequence, null, expandable ? pathPrefix : null, null, null, rootThis);
        }
        final long[] counts = COUNTS.get();
        counts[0]++;
        counts[1] += answered;
        counts[2] += built;
    }

    private static JsonNode parseInput(final Object input) {
        if (input == null) {
            return null;
        }
        if (input instanceof VariantValue) {
            return ((VariantValue) input).node();
        }

        final String inputStr = input.toString();

        // Try to parse as JSON
        try {
            // Array text can carry Snowflake's bare `undefined` element token — see VariantUndefined.
            return VariantUndefined.readTree(JACKSON, inputStr);
        } catch (final Exception e) {
            // If not valid JSON, treat as string
            return new StringNode(inputStr);
        }
    }

    /**
     * Walk one container, emitting the rows its MODE calls for.
     *
     * <p>Recursion follows emission: a member the mode did not emit is not descended into either, which
     * is why {@code MODE => 'ARRAY'} over an object yields nothing at all however deep the arrays
     * underneath it are. A scalar is never expanded — only a container reaches here.
     *
     * <p>THIS is the container being walked, as a VARIANT ({@code thisValue}): every row a container
     * emits reports that container, so a recursive walk moves THIS down with it — {@code a.b} over {@code {"a":{"b":1}}}
     * reports {@code {"b":1}}, not the root — and the OUTER stand-in row of an empty nested container
     * reports that empty container (live-verified).
     */
    private void flattenElement(final JsonNode element, final String currentPath, final VariantValue thisValue,
                                final FlattenRows into, final Long sequence, final boolean descends) {
        if (element == null || element.isNull()) {
            return;
        }

        if (element.isObject()) {
            if (element.size() == 0 && outer) {
                // Empty object with outer=true
                answered++;
                into.add(sequence, null, currentPath, null, null, thisValue);
            } else {
                final Set<Map.Entry<String, JsonNode>> fields = element.properties();
                for (final Map.Entry<String, JsonNode> entry : fields) {
                    StatementCancellation.tick();
                    final String key = entry.getKey();
                    final JsonNode value = entry.getValue();
                    final boolean emitted = mode == FlattenMode.OBJECT || mode == FlattenMode.BOTH;
                    final boolean walked = descends && emitted && (value.isObject() || value.isArray());
                    final String newPath = emitted ? memberPath(currentPath, key) : null;

                    if (emitted) {
                        answered++;
                        into.add(sequence, key, newPath, null, member(nodeToValue(value)), thisValue);
                    }

                    // Recursive flattening
                    if (walked) {
                        flattenElement(value, newPath, (VariantValue) member(VariantValue.ofNode(value)), into, sequence, true);
                    }
                }
            }
        } else if (element.isArray()) {
            // FLATTEN SKIPS a VARIANT `undefined` element entirely — live-verified: over
            // ARRAY_CONSTRUCT(1,NULL,2) it yields 2 rows whose INDEX values are 0 and 2 (the ORIGINAL
            // positions, not renumbered), while over PARSE_JSON('[1,null,2]') it yields 3 rows with
            // TYPEOF(value) INTEGER / NULL_VALUE / INTEGER. An array whose elements are ALL `undefined`
            // behaves like an empty one: 0 rows, or the single OUTER row when outer => TRUE.
            int visible = 0;
            for (final JsonNode candidate : element) {
                StatementCancellation.tick();
                if (!VariantUndefined.isUndefined(candidate)) {
                    visible++;
                }
            }
            if (visible == 0 && outer) {
                // Empty array with outer=true
                answered++;
                into.add(sequence, null, currentPath, null, null, thisValue);
            } else {
                final boolean emitted = mode == FlattenMode.ARRAY || mode == FlattenMode.BOTH;
                for (int i = 0; i < element.size(); i++) {
                    StatementCancellation.tick();
                    final JsonNode value = element.get(i);
                    if (VariantUndefined.isUndefined(value)) {
                        continue;
                    }
                    final boolean walked = descends && emitted && (value.isObject() || value.isArray());
                    final String newPath = emitted ? elementPath(currentPath, i) : null;

                    if (emitted) {
                        answered++;
                        into.add(sequence, null, newPath, Long.valueOf(i), member(nodeToValue(value)), thisValue);
                    }

                    // Recursive flattening
                    if (walked) {
                        flattenElement(value, newPath, (VariantValue) member(VariantValue.ofNode(value)), into, sequence, true);
                    }
                }
            }
        }
    }

    /** A member of the container walked first, which holds it. */
    private static Object member(final Object value) {
        QueryMemory.sharedValue(value);
        return value;
    }

    private String memberPath(final String parent, final String key) {
        built++;
        return ExtractionPath.member(parent, key);
    }

    /** An element's path: for the first elements of an array that is the input itself, a text held ready. */
    private String elementPath(final String parent, final int index) {
        if (parent.isEmpty() && index < ELEMENT_PATHS.length) {
            return ELEMENT_PATHS[index];
        }
        built++;
        return parent + "[" + index + "]";
    }

    /**
     * The VALUE column keeps a scalar node's TYPE — a JSON boolean/number element stays a Boolean/Number
     * (Snowflake's FLATTEN value is a typed VARIANT), so re-aggregating it (OBJECT_AGG, ARRAY_AGG,
     * OBJECT_CONSTRUCT) does not turn {@code true} into the string {@code "true"}. Textual nodes unwrap to
     * their text; objects/arrays stay JSON text for path access.
     */
    private static Object nodeToValue(final JsonNode node) {
        if (node == null) {
            return null;
        }
        // An `undefined` ELEMENT never reaches here (the array walk skips it) and would read as SQL NULL.
        if (VariantUndefined.isUndefined(node)) {
            return null;
        }
        // A JSON null MEMBER is flattened as the typed VARIANT NULL_VALUE, not as SQL NULL — live
        // FLATTEN over PARSE_JSON('[1,null,2]') yields TYPEOF(value)
        // INTEGER / NULL_VALUE / INTEGER, and over PARSE_JSON('{"a":1,"b":null}') the b row's
        // TYPEOF(value) is 'NULL_VALUE'.
        if (node.isNull()) {
            return VariantValue.of("null");
        }
        // A member that kept its extended type (DATE, TIME, a TIMESTAMP, BINARY) yields that typed value, as a
        // member read by path does: TYPEOF(value) over ARRAY_CONSTRUCT(d) is DATE (live-verified).
        final Object typed = TypedScalarNode.typedValueOf(node);
        if (typed != null) {
            return typed;
        }
        // A UUID member stays the VARIANT that remembers its type (see UuidTextNode).
        if (UuidTextNode.holds(node) || DecfloatTextNode.holds(node)) {
            return VariantValue.ofNode(node);
        }
        if (node.isTextual()) {
            // Same disambiguation as path extraction: a string element that could be mistaken for a JSON
            // null or for JSON structure stays a VARIANT string.
            return VariantValue.ofStringMember(node);
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isLong() || node.isInt()) {
            return node.asLong();
        }
        // A whole DECIMAL out of a scaled NUMBER stays a VARIANT, since only its node knows the kind.
        if (node instanceof DecimalOriginNode) {
            return VariantValue.ofNode(node);
        }
        if (node.isBigInteger() || node.isBigDecimal()) {
            return node.decimalValue();
        }
        if (node.isNumber()) {
            return node.asDouble();
        }
        return VariantValue.ofNode(node);
    }

    /**
     * How many inputs this thread's FLATTEN calls have answered so far; the difference between two readings is
     * the number answered between them.
     *
     * @return the count
     */
    public static long inputsAnswered() {
        return COUNTS.get()[0];
    }

    /**
     * How many rows this thread's FLATTEN calls have answered so far.
     *
     * @return the count
     */
    public static long rowsAnswered() {
        return COUNTS.get()[1];
    }

    /**
     * How many PATH texts this thread's FLATTEN calls have built anew so far: none for the first elements of an
     * array that is the input itself, whose paths are held ready.
     *
     * @return the count
     */
    public static long pathsBuilt() {
        return COUNTS.get()[2];
    }
}
