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

package dev.frostlake.executor.expressions;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.executor.ParameterReferences;
import dev.frostlake.executor.SqlArgumentText;
import dev.frostlake.metastore.model.Function;
import dev.frostlake.metastore.model.Parameter;
import dev.frostlake.types.DataType;
import dev.frostlake.types.NumericType;
import dev.frostlake.types.StringType;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A SQL function's body over a call's arguments is the very expression a parse of the body with the arguments written
 * into it builds - nodes, values, types and positions - whether or not calls with arguments written alike came before.
 */
public class SqlBodyTemplateTest extends BaseDatabaseTest {

    private static final String[] BODIES = {
        "x + 1", "x * x - y", "-x", "- x", "CASE x WHEN 5 THEN 'five' WHEN y THEN 'y' ELSE 'other' END",
        "CASE WHEN x > y THEN x ELSE y END", "x BETWEEN y AND 100", "x IN (1, y, 3)", "x NOT IN (y, 7)",
        "x IS NULL OR y IS NOT NULL", "ROUND(x, 1) + ABS(y)", "COALESCE(x, y, 0)", "x::VARCHAR || '-' || y",
        "x\n  +\n y", "IFF(x = y, x, NULL)", "x LIKE 'a%'", "[x, y]", "{'a': x}", "x::NUMBER(10,2)", "SELECT x + y",
        "(x)", "((x + y) * 2) >= y", "DATEADD(day, x, '2024-01-01'::DATE)", "x % 3 + x / 7"};

    private static final Object[] NUMBERS = {5L, 7L, 9L, 0L, -3L, -4L, 12L, 34L, 56L, new BigDecimal("1.50"),
        new BigDecimal("2.75"), new BigDecimal("-2.75"), new BigDecimal("-9.25"), 123456789012345678L,
        new BigDecimal("99999999999999999999999999999999999999"), 8L, null, 5L};

    private static final Object[] TEXTS = {"abc", "xyz", "", "a", "b", "it's", "at's", "a\\b", "line\nend", "two\nend",
        "\u00e9\u00e8", "\uD83D\uDE00", "'", "\"q\"", "12", "34", null, "abc"};

    @BeforeEach
    public void requireTheEmbeddedEngine() {
        Assumptions.assumeFalse(sessionLivesElsewhere(), "reads the engine's own expressions");
    }

    @Test
    public void numbersAreReadAsAParseReadsThem() {
        final DataType[] written = {null, new NumericType("NUMBER", 38, 0), new NumericType("NUMBER", 10, 2)};
        for (final DataType type : written) {
            assertEveryBody(new NumericType("NUMBER", 38, 2), NUMBERS, type);
        }
    }

    @Test
    public void floatsAreReadAsAParseReadsThem() {
        assertEveryBody(new NumericType("FLOAT", 0, 0), new Object[] {1.5, 2.5, -1.5, 1e300, 2e300, 1e-7, 0.1, 5.0, 6.0}, null);
    }

    @Test
    public void textsAreReadAsAParseReadsThem() {
        assertEveryBody(new StringType("VARCHAR", 16777216), TEXTS, null);
    }

    private void assertEveryBody(final DataType type, final Object[] values, final DataType written) {
        for (final String body : BODIES) {
            final List<Parameter> parameters = new ArrayList<Parameter>();
            parameters.add(new Parameter("X", type));
            parameters.add(new Parameter("Y", type));
            final Function function = new Function("FX", parameters, type, body, false);
            final SqlBodyPlan plan = SqlBodyPlan.of(function, engine.getExecutor(), engine.getFunctionRegistry());
            for (int round = 0; round < 2; round++) {
                for (int i = 0; i < values.length; i++) {
                    final List<String> arguments = new ArrayList<String>();
                    arguments.add(textOf(plan.parameters().get(0), values[i], written));
                    arguments.add(textOf(plan.parameters().get(1), values[(i * 5 + round) % values.length], written));
                    final String text = ParameterReferences.bound(plan.expression(), plan.names(), arguments).trim();
                    final Expression parsed = AntlrExpressionParser.parse(text);
                    CallOrdinalWalk.number(parsed);
                    assertSameExpression(text, parsed, plan.expressionOver(arguments));
                }
            }
        }
    }

    private static String textOf(final Parameter parameter, final Object value, final DataType written) {
        return SqlArgumentText.forParameter(value, parameter.getDataType(), false, written);
    }

    private static void assertSameExpression(final String text, final Expression expected, final Expression actual) {
        assertEquals(AstPrinterVisitor.print(expected), AstPrinterVisitor.print(actual), text);
        assertDeepEquals(text, "", expected, actual, new IdentityHashMap<Object, Object>());
    }

    /** Field by field through the engine's own objects, so that every value, type and position is compared. */
    private static void assertDeepEquals(final String text, final String path, final Object expected,
                                         final Object actual, final Map<Object, Object> seen) {
        if (expected == null || actual == null) {
            assertEquals(expected, actual, text + " at " + path);
            return;
        }
        assertEquals(expected.getClass(), actual.getClass(), text + " at " + path);
        if (expected instanceof List) {
            final List<?> left = (List<?>) expected;
            final List<?> right = (List<?>) actual;
            assertEquals(left.size(), right.size(), text + " at " + path);
            for (int i = 0; i < left.size(); i++) {
                assertDeepEquals(text, path + "[" + i + "]", left.get(i), right.get(i), seen);
            }
            return;
        }
        if (expected instanceof Map) {
            assertDeepEquals(text, path + ".keys", new ArrayList<Object>(((Map<?, ?>) expected).keySet()),
                new ArrayList<Object>(((Map<?, ?>) actual).keySet()), seen);
            assertDeepEquals(text, path + ".values", new ArrayList<Object>(((Map<?, ?>) expected).values()),
                new ArrayList<Object>(((Map<?, ?>) actual).values()), seen);
            return;
        }
        if (!expected.getClass().getName().startsWith("dev.frostlake.") || expected.getClass().isEnum()) {
            assertEquals(expected, actual, text + " at " + path);
            return;
        }
        if (seen.put(expected, actual) != null) {
            return;
        }
        for (Class<?> type = expected.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (final Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                field.setAccessible(true);
                try {
                    assertDeepEquals(text, path + "." + field.getName(), field.get(expected), field.get(actual), seen);
                } catch (final IllegalAccessException unreadable) {
                    throw new IllegalStateException(unreadable);
                }
            }
        }
    }
}
