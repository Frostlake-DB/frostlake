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

package dev.frostlake.functions;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.executor.RelationShapeOnly;
import dev.frostlake.executor.SystemWait;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A SYSTEM$WAIT that is only compiled does not wait: a SQL function's body and a view's query are worked out for
 * their columns' types when they are created, and creating one whose body waits slept for the whole of the wait.
 * A call made while a relation is read for its shape alone answers its sentence at once - the type derived is the
 * same, and what it refuses it refuses as before - and creation makes its calls in no other way; the function and
 * the view wait when they are read. A wait that slept would be ended here by the interrupt its thread carries.
 */
public class SystemWaitCompiledOnlyTest {

    /** Whether each call of the function the bodies below call was made for a relation's shape alone. */
    private static final List<Boolean> FOR_SHAPE = Collections.synchronizedList(new ArrayList<Boolean>());

    private DatabaseEngine engine;

    /**
     * Called by the function the bodies below call: notes whether the call is made for a relation's shape alone.
     *
     * @return a text
     */
    public static String told() {
        FOR_SHAPE.add(Boolean.valueOf(RelationShapeOnly.isActive()));
        return "told";
    }

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        engine.execute("CREATE DATABASE cw");
        engine.execute("USE cw.PUBLIC");
    }

    @AfterEach
    public void tearDown() {
        Thread.interrupted();
        engine.shutdown();
    }

    private String outcome(final String sql) {
        try {
            final ExecutionResult result = engine.execute(sql);
            if (!result.isSuccess()) {
                return "REFUSED " + result.getErrorMessage();
            }
            final StringBuilder out = new StringBuilder();
            for (final ResultSet rows : result.getResultSets()) {
                for (final Row row : rows.getRows()) {
                    out.append(out.length() == 0 ? "" : " ;; ");
                    for (int i = 0; i < row.getValues().size(); i++) {
                        out.append(i == 0 ? "" : "|").append(row.getValues().get(i));
                    }
                }
            }
            return out.toString();
        } catch (final RuntimeException refused) {
            return "REFUSED " + refused.getMessage();
        }
    }

    /** What a statement answers on a thread that carries an interrupt, which ends any sleep at once. */
    private String outcomeUnderInterrupt(final String sql) {
        Thread.currentThread().interrupt();
        try {
            return outcome(sql);
        } finally {
            Thread.interrupted();
        }
    }

    private static List<Object> arguments(final Object... values) {
        final List<Object> arguments = new ArrayList<Object>();
        for (final Object value : values) {
            arguments.add(value);
        }
        return arguments;
    }

    @Test
    public void aCallReadForItsShapeAnswersWithoutWaiting() {
        final boolean previous = RelationShapeOnly.begin();
        Thread.currentThread().interrupt();
        try {
            assertEquals("waited 30 seconds", SystemWait.waitFor(arguments(BigDecimal.valueOf(30))));
            assertEquals("waited 2 hours", SystemWait.waitFor(arguments(BigDecimal.valueOf(2), "HOURS")));
        } finally {
            Thread.interrupted();
            RelationShapeOnly.end(previous);
        }
    }

    @Test
    public void aBodyIsWorkedOutAtCreationForItsShapeAlone() {
        assertEquals("Function TOLD successfully created.", outcome("""
            CREATE FUNCTION told() RETURNS VARCHAR LANGUAGE JAVA HANDLER = 'Told.told' AS $$
            class Told {
                public static String told() {
                    return dev.frostlake.functions.SystemWaitCompiledOnlyTest.told();
                }
            }
            $$"""));
        final String[][] created = {
            {"CREATE VIEW told_view AS SELECT told() AS w", "View TOLD_VIEW successfully created."},
            {"CREATE FUNCTION told_value() RETURNS VARCHAR AS 'told()'", "Function TOLD_VALUE successfully created."},
            {"CREATE FUNCTION told_query() RETURNS VARCHAR AS 'SELECT told()'",
                "Function TOLD_QUERY successfully created."},
            {"CREATE FUNCTION told_rows() RETURNS TABLE (w VARCHAR) AS 'SELECT told()'",
                "Function TOLD_ROWS successfully created."},
        };
        for (final String[] one : created) {
            FOR_SHAPE.clear();
            assertEquals(one[1], outcome(one[0]));
            assertFalse(FOR_SHAPE.isEmpty(), one[0] + " works its body out");
            assertFalse(FOR_SHAPE.contains(Boolean.FALSE), one[0] + " called the function as a row's value");
        }
        FOR_SHAPE.clear();
        assertEquals("told", outcome("SELECT w FROM told_view"));
        assertTrue(FOR_SHAPE.contains(Boolean.FALSE), "a row read from the view calls the function for its value");
        // So a body that waits is created without waiting: thirty seconds each, were the calls to sleep.
        assertEquals("Function WAITS_LONG successfully created.",
            outcome("CREATE FUNCTION waits_long() RETURNS VARCHAR AS 'SYSTEM$WAIT(30)'"));
        assertEquals("Function WAITS_LONG_LENGTH successfully created.",
            outcome("CREATE FUNCTION waits_long_length() RETURNS NUMBER AS 'LENGTH(SYSTEM$WAIT(30))'"));
        assertEquals("Function WAITS_LONG_QUERY successfully created.",
            outcome("CREATE FUNCTION waits_long_query() RETURNS VARCHAR AS 'SELECT SYSTEM$WAIT(30)'"));
        assertEquals("Function WAITS_LONG_ROWS successfully created.",
            outcome("CREATE FUNCTION waits_long_rows() RETURNS TABLE (w VARCHAR) AS 'SELECT SYSTEM$WAIT(30)'"));
        assertEquals("View WAITS_LONG_VIEW successfully created.",
            outcome("CREATE VIEW waits_long_view AS SELECT SYSTEM$WAIT(30) AS w"));
    }

    @Test
    public void whatIsCreatedWaitsWhenItIsRead() {
        outcome("CREATE FUNCTION waits_briefly() RETURNS VARCHAR AS 'SYSTEM$WAIT(1, ''MILLISECONDS'')'");
        outcome("CREATE FUNCTION waits_briefly_rows() RETURNS TABLE (w VARCHAR) AS "
            + "'SELECT SYSTEM$WAIT(1, ''MILLISECONDS'')'");
        outcome("CREATE VIEW waits_briefly_view AS SELECT SYSTEM$WAIT(1, 'MILLISECONDS') AS w");
        assertEquals("waited 1 milliseconds", outcome("SELECT waits_briefly()"));
        assertEquals("waited 1 milliseconds", outcome("SELECT w FROM TABLE(waits_briefly_rows())"));
        assertEquals("waited 1 milliseconds", outcome("SELECT w FROM waits_briefly_view"));
        // Read on a thread that carries an interrupt, the wait is a sleep that ends as a canceled statement does.
        assertEquals("REFUSED SQL execution canceled", outcomeUnderInterrupt("SELECT w FROM waits_briefly_view"));
        assertEquals("REFUSED SQL execution canceled",
            outcomeUnderInterrupt("SELECT w FROM TABLE(waits_briefly_rows())"));
    }

    @Test
    public void theTypeDerivedAndTheRefusalsAreAsBefore() {
        outcome("CREATE VIEW waits_view AS SELECT SYSTEM$WAIT(30) AS w, LENGTH(SYSTEM$WAIT(30)) AS n");
        assertEquals("W|TEXT ;; N|NUMBER", outcome("""
            SELECT column_name, data_type FROM information_schema.columns
            WHERE table_name = 'WAITS_VIEW' ORDER BY ordinal_position"""));
        assertEquals("W|VARCHAR(16777216)|COLUMN|Y|null|N|N|null|null|null|null|null|null ;; "
            + "N|NUMBER(18,0)|COLUMN|Y|null|N|N|null|null|null|null|null|null", outcome("DESCRIBE VIEW waits_view"));
        // An amount or a unit the call refuses is refused as the view or the query body compiles.
        final String noConstant = """
            REFUSED SQL compilation error:
            argument 0 to function SqlIdentifier{qualifierNames=[], identifierName=SYSTEM$WAIT} needs to be \
            constant, found '%s'""";
        assertEquals(String.format(noConstant, "TO_NUMBER('soon', 18, 0)"),
            outcome("CREATE VIEW waits_text_view AS SELECT SYSTEM$WAIT('soon') AS w"));
        assertEquals(String.format(noConstant, "TO_NUMBER('soon', 18, 0)"),
            outcome("CREATE FUNCTION waits_text_query() RETURNS VARCHAR AS 'SELECT SYSTEM$WAIT(''soon'')'"));
        assertEquals(String.format(noConstant, "CAST(1.5 AS NUMBER(18,0))"),
            outcome("CREATE VIEW waits_fraction_view AS SELECT SYSTEM$WAIT(1.5) AS w"));
        assertEquals("""
            REFUSED SQL compilation error: error line seconds at position {1}

            Invalid unit of time '{2}'.
            Use one of DAYS, HOURS, MINUTES, SECONDS, MILLISECONDS, MICROSECONDS, NANOSECONDS.""",
            outcome("CREATE VIEW waits_unit_view AS SELECT SYSTEM$WAIT(1, 'seconds') AS w"));
        assertEquals("""
            REFUSED SQL compilation error: error line 1 at position 41
            Invalid argument types for function 'SYSTEM$WAIT': (BOOLEAN)""",
            outcome("CREATE VIEW waits_boolean_view AS SELECT SYSTEM$WAIT(TRUE) AS w"));
        // A NULL amount is a fault of the row that reads it, and so is whatever an expression body is called with.
        assertEquals("View WAITS_NULL_VIEW successfully created.",
            outcome("CREATE VIEW waits_null_view AS SELECT SYSTEM$WAIT(NULL) AS w"));
        assertEquals("Function WAITS_TEXT successfully created.",
            outcome("CREATE FUNCTION waits_text() RETURNS VARCHAR AS 'SYSTEM$WAIT(''soon'')'"));
        assertEquals("Function WAITS_UNIT successfully created.",
            outcome("CREATE FUNCTION waits_unit() RETURNS VARCHAR AS 'SYSTEM$WAIT(1, ''seconds'')'"));
    }
}
