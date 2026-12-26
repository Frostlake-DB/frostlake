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

package dev.frostlake.query;

import org.junit.jupiter.api.Test;

/**
 * A name under INFORMATION_SCHEMA that is no scalar or aggregate built-in — a table function's called as a scalar
 * function, or none at all — is an unknown function by its whole name, and under a database that is not there any
 * name is refused for the database with error 2001, before a row is read. SNOWFLAKE.CORE.GET_CONTACTS is a table
 * function by that name only (live-verified).
 */
public class InformationSchemaQualifiedCallTest extends MeasuredCellsTestSupport {

    @Test
    public void aTableFunctionCalledAsAScalarOneIsUnknownByItsWholeName() {
        assertCells(new String[][] {
            {"SELECT test_db.INFORMATION_SCHEMA.TAG_REFERENCES('t1', 'table')",
                "REFUSED SQL compilation error: | Unknown function TEST_DB.INFORMATION_SCHEMA.TAG_REFERENCES."},
            {"SELECT INFORMATION_SCHEMA.TAG_REFERENCES('t1', 'table')",
                "REFUSED SQL compilation error: | Unknown function INFORMATION_SCHEMA.TAG_REFERENCES."},
            {"SELECT test_db.information_schema.tag_references_all_columns('t1', 'table')", "REFUSED SQL compilation "
                + "error: | Unknown function TEST_DB.INFORMATION_SCHEMA.TAG_REFERENCES_ALL_COLUMNS."},
            {"SELECT test_db.INFORMATION_SCHEMA.GET_CONTACTS('t1', 'table')",
                "REFUSED SQL compilation error: | Unknown function TEST_DB.INFORMATION_SCHEMA.GET_CONTACTS."},
            {"SELECT INFORMATION_SCHEMA.FLATTEN(1)",
                "REFUSED SQL compilation error: | Unknown function INFORMATION_SCHEMA.FLATTEN."},
            {"SELECT test_db.INFORMATION_SCHEMA.SPLIT_TO_TABLE('a', ',')",
                "REFUSED SQL compilation error: | Unknown function TEST_DB.INFORMATION_SCHEMA.SPLIT_TO_TABLE."},
            {"CALL test_db.INFORMATION_SCHEMA.TAG_REFERENCES('t1', 'table')",
                "REFUSED SQL compilation error: | Unknown function TEST_DB.INFORMATION_SCHEMA.TAG_REFERENCES."},
            {"CALL INFORMATION_SCHEMA.NOSUCHPROC()",
                "REFUSED SQL compilation error: | Unknown function INFORMATION_SCHEMA.NOSUCHPROC."},
        });
    }

    @Test
    public void aMissingDatabaseIsRefusedWhateverTheName() {
        assertCells(new String[][] {
            {"SELECT NOSUCH.INFORMATION_SCHEMA.TAG_REFERENCES('t1', 'table')",
                "REFUSED SQL compilation error: | Object 'NOSUCH' does not exist or not authorized."},
            {"SELECT NOSUCH.INFORMATION_SCHEMA.GET_CONTACTS('t1', 'table')",
                "REFUSED SQL compilation error: | Object 'NOSUCH' does not exist or not authorized."},
            {"SELECT NOSUCH.INFORMATION_SCHEMA.NOSUCHFN(1)",
                "REFUSED SQL compilation error: | Object 'NOSUCH' does not exist or not authorized."},
            {"SELECT NOSUCH.INFORMATION_SCHEMA.QUERY_HISTORY()",
                "REFUSED SQL compilation error: | Object 'NOSUCH' does not exist or not authorized."},
            {"SELECT \"NoSuch\".INFORMATION_SCHEMA.UPPER('a')",
                "REFUSED SQL compilation error: | Object 'NoSuch' does not exist or not authorized."},
            {"SELECT \"NoSuch\".INFORMATION_SCHEMA.TAG_REFERENCES('t1', 'table')",
                "REFUSED SQL compilation error: | Object 'NoSuch' does not exist or not authorized."},
            {"SELECT NOSUCH.INFORMATION_SCHEMA.UPPER('a') FROM (SELECT 1) WHERE FALSE",
                "REFUSED SQL compilation error: | Object 'NOSUCH' does not exist or not authorized."},
            {"SELECT NOSUCH.INFORMATION_SCHEMA.GET_CONTACTS('t1', 'table') FROM (SELECT 1) WHERE FALSE",
                "REFUSED SQL compilation error: | Object 'NOSUCH' does not exist or not authorized."},
            {"SELECT NOSUCHFN(1), NOSUCH.INFORMATION_SCHEMA.TAG_REFERENCES('t1', 'table')",
                "REFUSED SQL compilation error: | Object 'NOSUCH' does not exist or not authorized."},
            {"CALL NOSUCH.INFORMATION_SCHEMA.TAG_REFERENCES('t1', 'table')",
                "REFUSED SQL compilation error: | Object 'NOSUCH' does not exist or not authorized."},
            {"CALL NOSUCH.INFORMATION_SCHEMA.UPPER('a')",
                "REFUSED SQL compilation error: | Object 'NOSUCH' does not exist or not authorized."},
            {"""
                BEGIN
                  EXECUTE IMMEDIATE 'SELECT NOSUCH.INFORMATION_SCHEMA.UPPER(''a'')';
                  RETURN 'ran';
                EXCEPTION
                  WHEN OTHER THEN RETURN SQLCODE || ' ' || SQLSTATE;
                END""", "2001 02000"},
        });
    }

    @Test
    public void getContactsIsSnowflakeCoreOnly() {
        assertCells(new String[][] {
            {"SELECT * FROM TABLE(NOSUCH.INFORMATION_SCHEMA.GET_CONTACTS('t1', 'table'))",
                "REFUSED SQL compilation error: | Unknown table function NOSUCH.INFORMATION_SCHEMA.GET_CONTACTS"},
            {"SELECT * FROM TABLE(test_db.INFORMATION_SCHEMA.GET_CONTACTS('t1', 'table'))",
                "REFUSED SQL compilation error: | Unknown table function TEST_DB.INFORMATION_SCHEMA.GET_CONTACTS"},
            {"SELECT * FROM TABLE(NOSUCH.INFORMATION_SCHEMA.GET_CONTACTS())",
                "REFUSED SQL compilation error: | Unknown table function NOSUCH.INFORMATION_SCHEMA.GET_CONTACTS"},
            {"SELECT * FROM TABLE(GET_CONTACTS('t1', 'table'))",
                "REFUSED SQL compilation error: | Unknown table function GET_CONTACTS"},
            {"SELECT * FROM TABLE(INFORMATION_SCHEMA.GET_CONTACTS('t1', 'table'))",
                "REFUSED SQL compilation error: | Unknown table function INFORMATION_SCHEMA.GET_CONTACTS"},
            {"SELECT * FROM TABLE(PUBLIC.GET_CONTACTS('t1', 'table'))",
                "REFUSED SQL compilation error: | Unknown user-defined table function PUBLIC.GET_CONTACTS"},
            {"SELECT * FROM TABLE(SNOWFLAKE.NOSUCH.GET_CONTACTS('t1', 'table'))",
                "REFUSED SQL compilation error: | Unknown user-defined table function SNOWFLAKE.NOSUCH.GET_CONTACTS"},
            {"""
                BEGIN
                  EXECUTE IMMEDIATE 'SELECT * FROM TABLE(NOSUCH.INFORMATION_SCHEMA.GET_CONTACTS(''t1'', ''table''))';
                  RETURN 'ran';
                EXCEPTION
                  WHEN OTHER THEN RETURN SQLCODE || ' ' || SQLSTATE;
                END""", "2142 42601"},
        });
    }
}
