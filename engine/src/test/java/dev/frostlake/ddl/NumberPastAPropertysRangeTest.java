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
package dev.frostlake.ddl;

import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.Test;

/**
 * A number past the range the property or the parameter it is given to keeps is refused as a value it does not take,
 * and words that name no privilege are a syntax error where they stop naming one: no refusal is the text of an
 * exception the engine met inside.
 */
public class NumberPastAPropertysRangeTest extends MeasuredCellsTestSupport {

    private static final String HUGE = "99999999999999999999999";

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE t (a INT)");
        engine.execute("CREATE SEQUENCE sq");
        engine.execute("CREATE ROLE IF NOT EXISTS past_range_role");
    }

    private void refusedValue(final String value, final String parameter, final String sql) {
        assertEngineAnswer("REFUSED SQL compilation error: | invalid value [" + value + "] for parameter '" + parameter
            + "'", sql);
    }

    private void refusedProperty(final String value, final String property, final String sql) {
        assertEngineAnswer("REFUSED SQL compilation error: | invalid value '" + value + "' for property '" + property
            + "'", sql);
    }

    @Test
    public void aSequencesStartAndStep() {
        refusedProperty(HUGE, "SEQUENCE_START", "CREATE SEQUENCE s2 START WITH " + HUGE);
        refusedProperty("-" + HUGE, "SEQUENCE_START", "CREATE SEQUENCE s2 START WITH -" + HUGE);
        refusedProperty(HUGE, "SEQUENCE_INCREMENT", "CREATE SEQUENCE s2 INCREMENT BY " + HUGE);
        refusedProperty(HUGE, "SEQUENCE_INCREMENT", "ALTER SEQUENCE sq SET INCREMENT BY " + HUGE);
        refusedProperty(HUGE, "SEQUENCE_START", "CREATE TABLE t2 (a INT IDENTITY(" + HUGE + ", 1))");
        refusedProperty("-" + HUGE, "SEQUENCE_INCREMENT", "CREATE TABLE t2 (a INT AUTOINCREMENT START 1 INCREMENT -"
            + HUGE + ")");
        engine.execute("CREATE SEQUENCE least START WITH -9223372036854775808");
        assertEngineAnswer("-9223372036854775808", "SELECT least.NEXTVAL");
    }

    @Test
    public void aRetentionAndAnExtensionPastTheirCeiling() {
        final String retention = "REFUSED SQL compilation error: | Exceeds maximum allowable retention time (90 day(s)).";
        assertEngineAnswer(retention, "ALTER TABLE t SET DATA_RETENTION_TIME_IN_DAYS = " + HUGE);
        assertEngineAnswer(retention, "CREATE DATABASE d2 DATA_RETENTION_TIME_IN_DAYS = " + HUGE);
        assertEngineAnswer("REFUSED SQL compilation error: | Exceeds maximum allowable extension time (90).",
            "ALTER TABLE t SET MAX_DATA_EXTENSION_TIME_IN_DAYS = " + HUGE);
    }

    @Test
    public void aWarehousesNumbers() {
        refusedProperty(HUGE, "AUTO_SUSPEND", "CREATE WAREHOUSE w2 AUTO_SUSPEND = " + HUGE);
        refusedProperty(HUGE, "MIN_CLUSTER_COUNT", "CREATE WAREHOUSE w2 MIN_CLUSTER_COUNT = " + HUGE);
        refusedProperty(HUGE, "MAX_CLUSTER_COUNT", "CREATE WAREHOUSE w2 MAX_CLUSTER_COUNT = " + HUGE);
        refusedValue(HUGE, "MAX_CONCURRENCY_LEVEL", "CREATE WAREHOUSE w2 MAX_CONCURRENCY_LEVEL = " + HUGE);
        refusedValue(HUGE, "STATEMENT_TIMEOUT_IN_SECONDS",
            "CREATE WAREHOUSE w2 STATEMENT_TIMEOUT_IN_SECONDS = " + HUGE);
    }

    @Test
    public void anAlertsFailuresAndAnExceptionsCode() {
        refusedValue(HUGE, "SUSPEND_ALERT_AFTER_NUM_FAILURES", "CREATE ALERT al WAREHOUSE = COMPUTE_WH SCHEDULE = "
            + "'60 MINUTE' SUSPEND_ALERT_AFTER_NUM_FAILURES = " + HUGE + " IF (EXISTS (SELECT 1)) THEN SELECT 1");
        assertEngineAnswer("REFUSED SQL compilation error: error line 1 at position 8 |  Invalid error code "
            + "'-99,999,999,999,999,999,999,999'. Must be between -20,999 and -20,000",
            "DECLARE e EXCEPTION (-" + HUGE + ", 'kaput'); BEGIN RAISE e; END");
    }

    @Test
    public void wordsThatNameNoPrivilege() {
        final String line = "REFUSED SQL compilation error: | syntax error line 1 at position ";
        assertEngineAnswer(line + "13 unexpected 'INSERT'.",
            "GRANT INSERT INSERT ON TABLE t TO ROLE past_range_role");
        assertEngineAnswer(line + "13 unexpected 'TABLE'.", "GRANT SELECT TABLE ON t TO ROLE past_range_role");
        assertEngineAnswer(line + "21 unexpected 'ON'.",
            "GRANT CREATE MASKING ON SCHEMA test_schema TO ROLE past_range_role");
        assertEngineAnswer(line + "20 unexpected ','.",
            "GRANT CREATE MASKING, USAGE ON SCHEMA test_schema TO ROLE past_range_role");
        assertEngineAnswer(line + "14 unexpected 'INSERT'.",
            "REVOKE INSERT INSERT, UPDATE ON TABLE t FROM ROLE past_range_role");
        engine.execute("GRANT CREATE MASKING POLICY, USAGE ON SCHEMA test_schema TO ROLE past_range_role");
    }

    @Test
    public void aCopysSizeLimit() {
        engine.execute("CREATE STAGE limit_stage");
        refusedValue(HUGE, "SIZE_LIMIT", "COPY INTO t FROM @limit_stage SIZE_LIMIT = " + HUGE);
    }

    @Test
    public void aPlaceNoFrameReaches() {
        engine.execute("INSERT INTO t VALUES (1), (2)");
        assertEngineAnswer("null ;; null", "SELECT NTH_VALUE(a, " + HUGE + ") OVER (ORDER BY a) FROM t");
    }

    @Test
    public void anOffsetBeforeEveryTime() {
        assertEngineAnswer("REFUSED Time travel data is not available for table T. The requested time is either beyond "
            + "the allowed time travel period or before the object creation time.",
            "SELECT * FROM t AT(OFFSET => -" + HUGE + ")");
    }

    @Test
    public void aColumnNumberNoSourceHas() {
        final String refusal = "REFUSED SQL compilation error: error line 1 at position 7 | invalid identifier '";
        assertEngineAnswer(refusal + "$" + HUGE + "'", "SELECT $" + HUGE + " FROM t");
        assertEngineAnswer(refusal + "T.$" + HUGE + "'", "SELECT t.$" + HUGE + " FROM t");
    }
}
