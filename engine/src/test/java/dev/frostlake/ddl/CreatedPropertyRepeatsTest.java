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
 * A property written twice is refused by the statement's shape alone (live-verified): a CREATE SCHEMA's or a
 * CREATE SEQUENCE's before any name it holds is judged or resolved, and the repeats of a CREATE TABLE, VIEW, SCHEMA
 * or SEQUENCE and of an ALTER SESSION while the block holding the statement compiles, in a branch that never runs
 * too. A schema's or a sequence's property is the same property in the same spelling, named as written; a sequence's
 * bounds and ordering are named SEQUENCE_START, SEQUENCE_INCREMENT and SEQUENCE_ORDER whatever their spelling.
 */
public class CreatedPropertyRepeatsTest extends MeasuredCellsTestSupport {

    private static final String COMMENT = "REFUSED SQL compilation error: | duplicate property 'COMMENT';";
    private static final String RETENTION =
        "REFUSED SQL compilation error: | duplicate property 'DATA_RETENTION_TIME_IN_DAYS';";
    private static final String ORDER = "REFUSED SQL compilation error: | duplicate property 'SEQUENCE_ORDER';";

    @Test
    public void aSchemaPropertyWrittenTwiceIsRefused() {
        assertCells(new String[][] {
            {"CREATE SCHEMA ds COMMENT='a' COMMENT='b'", COMMENT},
            {"CREATE SCHEMA ds2 DATA_RETENTION_TIME_IN_DAYS=1 DATA_RETENTION_TIME_IN_DAYS=2", RETENTION},
            {"CREATE SCHEMA ds3 COMMENT='a' DATA_RETENTION_TIME_IN_DAYS=1 COMMENT='b'", COMMENT},
            {"CREATE OR REPLACE TRANSIENT SCHEMA ds4 WITH MANAGED ACCESS COMMENT='a' COMMENT='b'", COMMENT},
            {"CREATE SCHEMA ds5 MAX_DATA_EXTENSION_TIME_IN_DAYS=1 MAX_DATA_EXTENSION_TIME_IN_DAYS=2",
                "REFUSED SQL compilation error: | duplicate property 'MAX_DATA_EXTENSION_TIME_IN_DAYS';"},
            {"CREATE SCHEMA es11 DEFAULT_DDL_COLLATION='en' DEFAULT_DDL_COLLATION='fr'",
                "REFUSED SQL compilation error: | duplicate property 'DEFAULT_DDL_COLLATION';"},
            {"CREATE SCHEMA es12 COMMENT='a', COMMENT='b'", COMMENT},
            {"CREATE OR ALTER SCHEMA es15 COMMENT='a' COMMENT='b'", COMMENT},
            {"CREATE SCHEMA hs13 CLASSIFICATION_PROFILE='a' CLASSIFICATION_PROFILE='b'",
                "REFUSED SQL compilation error: | duplicate property 'CLASSIFICATION_PROFILE';"},
        });
    }

    @Test
    public void aSchemaRepeatIsRefusedBeforeAnythingElse() {
        assertCells(new String[][] {
            {"CREATE SCHEMA es1 FOO=1 COMMENT='a' COMMENT='b'", COMMENT},
            {"CREATE SCHEMA hs7 FOO=1 FOO=2", "REFUSED SQL compilation error: | duplicate property 'FOO';"},
            {"CREATE SCHEMA hs9 COMMENT='a' FOO=1 FOO=2 COMMENT='b'",
                "REFUSED SQL compilation error: | duplicate property 'FOO';"},
            {"CREATE SCHEMA es6 COMMENT='a' DATA_RETENTION_TIME_IN_DAYS=1 DATA_RETENTION_TIME_IN_DAYS=1 COMMENT='b'",
                RETENTION},
            {"CREATE SCHEMA hs4 DATA_RETENTION_TIME_IN_DAYS=1 DATA_RETENTION_TIME_IN_DAYS='x'", RETENTION},
            {"CREATE SCHEMA nodb.es9 COMMENT='a' COMMENT='b'", COMMENT},
            {"CREATE SCHEMA es10 CLONE nosuch COMMENT='a' COMMENT='b'", COMMENT},
            {"CREATE SCHEMA test_schema COMMENT='a' COMMENT='b'", COMMENT},
            {"CREATE SCHEMA IF NOT EXISTS test_schema COMMENT='a' COMMENT='b'", COMMENT},
        });
    }

    @Test
    public void aSchemaPropertyInTwoSpellingsIsNoRepeat() {
        assertCells(new String[][] {
            {"CREATE SCHEMA hs3 default_ddl_collation='a' default_ddl_collation='b'",
                "REFUSED SQL compilation error: | duplicate property 'default_ddl_collation';"},
            {"CREATE SCHEMA hs6 Max_Data_Extension_Time_In_Days=1 Max_Data_Extension_Time_In_Days=2",
                "REFUSED SQL compilation error: | duplicate property 'Max_Data_Extension_Time_In_Days';"},
            {"CREATE SCHEMA hs8 foo=1 foo=2", "REFUSED SQL compilation error: | duplicate property 'foo';"},
            {"CREATE SCHEMA hs1 data_retention_time_in_days=1 DATA_RETENTION_TIME_IN_DAYS=2",
                "Schema HS1 successfully created."},
            {"CREATE SCHEMA hs2 comment='a' COMMENT='b'", "Schema HS2 successfully created."},
            {"CREATE SCHEMA es3 max_data_extension_time_in_days=1 MAX_DATA_EXTENSION_TIME_IN_DAYS=2",
                "Schema ES3 successfully created."},
        });
    }

    @Test
    public void aSequencePropertyWrittenTwiceIsRefused() {
        assertCells(new String[][] {
            {"CREATE SEQUENCE dq COMMENT='a' COMMENT='b'", COMMENT},
            {"CREATE SEQUENCE dq2 START=1 START=2",
                "REFUSED SQL compilation error: | duplicate property 'SEQUENCE_START';"},
            {"CREATE SEQUENCE dq3 INCREMENT=1 INCREMENT=2",
                "REFUSED SQL compilation error: | duplicate property 'SEQUENCE_INCREMENT';"},
            {"CREATE SEQUENCE dq4 ORDER NOORDER", ORDER},
            {"CREATE SEQUENCE fq3 ORDER ORDER", ORDER},
            {"CREATE SEQUENCE fq4 NOORDER NOORDER", ORDER},
            {"CREATE SEQUENCE kq7 WITH ORDER ORDER", ORDER},
            {"CREATE SEQUENCE fq15 START=1 NOORDER COMMENT='x' ORDER", ORDER},
            {"CREATE SEQUENCE dq5 START WITH 1 INCREMENT BY 1 COMMENT='a' ORDER COMMENT='b'", COMMENT},
            {"CREATE SEQUENCE fq13 START 1 INCREMENT 2 COMMENT='a', COMMENT='b'", COMMENT},
            {"CREATE SEQUENCE fq8 COMMENT='a' COMMENT=(x=1)", COMMENT},
            {"CREATE SEQUENCE kq8 COMMENT=(a=1) COMMENT=(b=2)", COMMENT},
            {"CREATE SEQUENCE kq9 comment=(a=1) comment='b'",
                "REFUSED SQL compilation error: | duplicate property 'comment';"},
            {"CREATE SEQUENCE fq17 COMMENT='a' COMMENT=NULL", COMMENT},
            {"CREATE OR REPLACE SEQUENCE kq10 COMMENT='a' COMMENT='b'", COMMENT},
            {"CREATE SEQUENCE kq4 start=1 START=2",
                "REFUSED SQL compilation error: | duplicate property 'SEQUENCE_START';"},
        });
    }

    @Test
    public void aSequenceRepeatIsRefusedBeforeAnythingElse() {
        assertCells(new String[][] {
            {"CREATE SEQUENCE f1 FOO=1 COMMENT='a' COMMENT='b'", COMMENT},
            {"CREATE SEQUENCE f6 START=1 COMMENT='a' COMMENT='b' START=2", COMMENT},
            {"CREATE SEQUENCE k1 FOO=1 COMMENT='a' FOO=2 COMMENT='b'",
                "REFUSED SQL compilation error: | duplicate property 'FOO';"},
            {"CREATE SEQUENCE k5 COMMENT='a' FOO=1 COMMENT='b' FOO=2", COMMENT},
            {"CREATE SEQUENCE f9 COMMENT='a' INCREMENT=0 COMMENT='b'", COMMENT},
            {"CREATE SEQUENCE nodb.f7 COMMENT='a' COMMENT='b'", COMMENT},
            {"CREATE SEQUENCE fqx", "Sequence FQX successfully created."},
            {"CREATE SEQUENCE fqx COMMENT='a' COMMENT='b'", COMMENT},
        });
    }

    @Test
    public void aSequencePropertyInTwoSpellingsIsTwoProperties() {
        assertCells(new String[][] {
            {"CREATE SEQUENCE k2 foo=1 FOO=2", "REFUSED SQL compilation error: | invalid property 'foo' for 'SEQUENCE'"},
            {"CREATE SEQUENCE k3 comment='a' COMMENT='b'", "Sequence K3 successfully created."},
        });
    }

    @Test
    public void aRepeatFailsTheBlockAsItCompiles() {
        assertCells(new String[][] {
            {block("CREATE VIEW dv2 COMMENT='a' COMMENT='b' AS SELECT 1 x"), COMMENT},
            {block("CREATE SECURE VIEW mv19 COMMENT='a' COMMENT='b' AS SELECT 1 x"), COMMENT},
            {block("CREATE VIEW mv20 (a COMMENT 'x') COMMENT='a' COMMENT='b' AS SELECT 1 x"), COMMENT},
            {block("CREATE VIEW mv11 FOO=1 FOO=2 AS SELECT 1 x"),
                "REFUSED SQL compilation error: | duplicate property 'FOO';"},
            {block("CREATE MATERIALIZED VIEW mv10 COMMENT='a' COMMENT='b' AS SELECT 1 x"), COMMENT},
            {block("CREATE SCHEMA ds9 COMMENT='a' COMMENT='b'"), COMMENT},
            {block("CREATE SCHEMA ds9 DATA_RETENTION_TIME_IN_DAYS=1 DATA_RETENTION_TIME_IN_DAYS=2"), RETENTION},
            {block("CREATE SCHEMA ms3 FOO=1 FOO=2"), "REFUSED SQL compilation error: | duplicate property 'FOO';"},
            {block("CREATE OR ALTER SCHEMA ms16 COMMENT='a' COMMENT='b'"), COMMENT},
            {block("CREATE SEQUENCE dq9 COMMENT='a' COMMENT='b'"), COMMENT},
            {block("CREATE SEQUENCE dq9 START=1 START=2"),
                "REFUSED SQL compilation error: | duplicate property 'SEQUENCE_START';"},
            {block("CREATE SEQUENCE mq1 ORDER NOORDER"), ORDER},
            {block("CREATE SEQUENCE mq2 FOO=1 FOO=2"), "REFUSED SQL compilation error: | duplicate property 'FOO';"},
            {block("CREATE DATABASE md12 COMMENT='a' COMMENT='b'"), COMMENT},
            {block("CREATE TABLE dt9 (x INT) DATA_RETENTION_TIME_IN_DAYS=1 DATA_RETENTION_TIME_IN_DAYS=2"),
                RETENTION},
            {block("CREATE TEMPORARY TABLE mt17 (x INT) DATA_RETENTION_TIME_IN_DAYS=1 "
                + "DATA_RETENTION_TIME_IN_DAYS=2"), RETENTION},
            {block("CREATE TABLE mt18 DATA_RETENTION_TIME_IN_DAYS=1 DATA_RETENTION_TIME_IN_DAYS=2 AS SELECT 1 x"),
                RETENTION},
            {block("CREATE TABLE mt8 (x INT) FOO=1 FOO=2"),
                "REFUSED SQL compilation error: | duplicate property 'FOO';"},
            {block("CREATE TABLE mt9 (x INT) MAX_DATA_EXTENSION_TIME_IN_DAYS=1 MAX_DATA_EXTENSION_TIME_IN_DAYS=2"),
                "REFUSED SQL compilation error: | duplicate property 'MAX_DATA_EXTENSION_TIME_IN_DAYS';"},
            {block("CREATE TABLE mt15 (x INT) DATA_RETENTION_TIME_IN_DAYS=1 COMMENT='a' COMMENT='b' "
                + "DATA_RETENTION_TIME_IN_DAYS=2"), COMMENT},
            {block("ALTER SESSION SET TIMEZONE='UTC' TIMEZONE='UTC'"),
                "REFUSED SQL compilation error: | duplicate property 'TIMEZONE';"},
            {block("ALTER SESSION SET TIMEZONE='UTC', TIMEZONE='UTC'"),
                "REFUSED SQL compilation error: | duplicate property 'TIMEZONE';"},
            {block("ALTER SESSION SET QUERY_TAG='a' QUERY_TAG='b'"),
                "REFUSED SQL compilation error: | duplicate property 'QUERY_TAG';"},
            {block("ALTER SESSION UNSET TIMEZONE, TIMEZONE"),
                "REFUSED SQL compilation error: | duplicate property 'TIMEZONE';"},
            {block("ALTER SESSION SET FOO=1 FOO=2"), "REFUSED SQL compilation error: | duplicate property 'FOO';"},
            {block("ALTER SESSION SET timezone='UTC' TIMEZONE='UTC'"), "ok"},
        });
    }

    /** An anonymous block holding the statement in a branch that never runs. */
    private static String block(final String statement) {
        return "EXECUTE IMMEDIATE $$BEGIN IF (FALSE) THEN " + statement + "; END IF; RETURN 'ok'; END$$";
    }
}
