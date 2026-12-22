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

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.ResultSetColumn;
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SNOWFLAKE.CORE.GET_CONTACTS(object_name, object_domain): the contacts attached to an object, a row per
 * purpose in the purposes' order, each with the contact's e-mail and URL and the domain it is attached at
 * (live-verified).
 */
public class GetContactsFunctionTest extends BaseDatabaseTest {

    private List<String> contacts(final String object, final String domain) {
        final ResultSet rows = engine.executeQuery("SELECT * FROM TABLE(SNOWFLAKE.CORE.GET_CONTACTS('" + object
            + "', '" + domain + "'))");
        final List<String> told = new ArrayList<>();
        for (final Row row : rows.getRows()) {
            told.add(row.getValue(0) + "|" + row.getValue(1) + "|" + row.getValue(2) + "|" + row.getValue(3) + "|"
                + row.getValue(4));
        }
        return told;
    }

    @Test
    public void aTablesContactsAreToldByPurpose() {
        engine.execute("CREATE CONTACT gc_mail EMAIL_DISTRIBUTION_LIST = 'a@example.com'");
        engine.execute("CREATE CONTACT gc_url URL = 'https://example.com/help'");
        engine.execute("CREATE TABLE gc_t (a INT)");
        assertTrue(contacts("gc_t", "TABLE").isEmpty(), "an object without contacts answers no rows");
        engine.execute("ALTER TABLE gc_t SET CONTACT SUPPORT = gc_mail, ACCESS_APPROVAL = gc_url");
        assertEquals("[ACCESS_APPROVAL|null|https://example.com/help|null|TABLE,"
            + " SUPPORT|a@example.com|null|null|TABLE]", contacts("gc_t", "TABLE").toString());
        assertEquals("[ACCESS_APPROVAL|null|https://example.com/help|null|TABLE,"
            + " SUPPORT|a@example.com|null|null|TABLE]", contacts("test_db.test_schema.gc_t", "table").toString(),
            "by a full name, the domain in either case");
        engine.execute("ALTER TABLE gc_t UNSET CONTACT SUPPORT");
        assertEquals("[ACCESS_APPROVAL|null|https://example.com/help|null|TABLE]", contacts("gc_t", "TABLE").toString());
    }

    @Test
    public void theColumnsAreTheAccounts() {
        engine.execute("CREATE TABLE gc_t (a INT)");
        final List<String> names = new ArrayList<>();
        for (final ResultSetColumn column : engine.executeQuery("SELECT * FROM"
                + " TABLE(SNOWFLAKE.CORE.GET_CONTACTS('gc_t', 'TABLE'))").getColumns()) {
            names.add(column.getName());
        }
        assertEquals("[PURPOSE, EMAIL, URL, USER, LEVEL]", names.toString());
    }

    /** With a contact named, only the purposes that contact is attached for are told; the contact has to exist. */
    @Test
    public void aNamedContactNarrowsThePurposes() {
        engine.execute("CREATE CONTACT gc_one EMAIL_DISTRIBUTION_LIST = 'one@example.com'");
        engine.execute("CREATE CONTACT gc_two URL = 'https://example.com/two'");
        engine.execute("CREATE TABLE gc_n (a INT)");
        engine.execute("ALTER TABLE gc_n SET CONTACT SUPPORT = gc_one, ACCESS_APPROVAL = gc_two, STEWARD = gc_one");
        assertEquals("[STEWARD|one@example.com|null|null|TABLE, SUPPORT|one@example.com|null|null|TABLE]",
            narrowed("'gc_n', 'TABLE', 'gc_one'").toString());
        assertEquals("[ACCESS_APPROVAL|null|https://example.com/two|null|TABLE]",
            narrowed("'gc_n', 'TABLE', 'test_db.test_schema.GC_TWO'").toString());
        assertEquals(3, narrowed("'gc_n', 'TABLE', NULL").size(), "a NULL contact is a contact not given");
        assertEquals("SQL compilation error:\nContact 'TEST_DB.TEST_SCHEMA.GC_NONE' does not exist or not authorized."
            + " Your primary role SYSADMIN must have at least one privilege granted on CONTACT "
            + "TEST_DB.TEST_SCHEMA.GC_NONE.", StatementAnswers.refusalOf(engine,
            "SELECT * FROM TABLE(SNOWFLAKE.CORE.GET_CONTACTS('gc_n', 'TABLE', 'gc_none'))"));
    }

    private List<String> narrowed(final String arguments) {
        final ResultSet rows = engine.executeQuery("SELECT * FROM TABLE(SNOWFLAKE.CORE.GET_CONTACTS(" + arguments
            + "))");
        final List<String> told = new ArrayList<>();
        for (final Row row : rows.getRows()) {
            told.add(row.getValue(0) + "|" + row.getValue(1) + "|" + row.getValue(2) + "|" + row.getValue(3) + "|"
                + row.getValue(4));
        }
        return told;
    }

    /** The object and its domain are required, a fourth argument is one too many, and a NULL is an argument missing. */
    @Test
    public void theArgumentsAreCounted() {
        engine.execute("CREATE TABLE gc_c (a INT)");
        assertEquals("SQL compilation error: error line 1 at position 20\n"
            + "too many arguments for function [GET_CONTACTS] expected 3, got 4", StatementAnswers.refusalOf(engine,
            "SELECT * FROM TABLE(SNOWFLAKE.CORE.GET_CONTACTS('gc_c', 'TABLE', 'x', 'y'))"));
        assertEquals("SQL compilation error: error line 1 at position 419\n"
            + "missing required argument [OBJECT_NAME] for function [GET_CONTACTS]", StatementAnswers.refusalOf(engine,
            "SELECT * FROM TABLE(SNOWFLAKE.CORE.GET_CONTACTS())"));
        assertEquals("SQL compilation error: error line 1 at position 419\n"
            + "missing required argument [DOMAIN] for function [GET_CONTACTS]", StatementAnswers.refusalOf(engine,
            "SELECT * FROM TABLE(SNOWFLAKE.CORE.GET_CONTACTS('gc_c'))"));
        assertEquals("SQL compilation error: error line 1 at position 419\n"
            + "missing required argument [OBJECT_NAME] for function [GET_CONTACTS]", StatementAnswers.refusalOf(engine,
            "SELECT * FROM TABLE(SNOWFLAKE.CORE.GET_CONTACTS(NULL, 'TABLE'))"));
        assertEquals("SQL compilation error: error line 1 at position 419\n"
            + "missing required argument [DOMAIN] for function [GET_CONTACTS]", StatementAnswers.refusalOf(engine,
            "SELECT * FROM TABLE(SNOWFLAKE.CORE.GET_CONTACTS('gc_c', NULL))"));
    }

    /** A word that names no domain is refused as written; a domain that holds no contacts here answers no rows. */
    @Test
    public void theDomainHasToBeOne() {
        engine.execute("CREATE TABLE gc_d (a INT)");
        engine.execute("CREATE VIEW gc_dv AS SELECT a FROM gc_d");
        assertEquals("Unknown domain: bogus.", StatementAnswers.refusalOf(engine,
            "SELECT * FROM TABLE(SNOWFLAKE.CORE.GET_CONTACTS('gc_d', 'bogus'))"));
        assertEquals("Unknown domain: TABLE .", StatementAnswers.refusalOf(engine,
            "SELECT * FROM TABLE(SNOWFLAKE.CORE.GET_CONTACTS('gc_d', 'TABLE '))"));
        assertTrue(contacts("test_schema", "SCHEMA").isEmpty());
        assertTrue(contacts("test_db", "database").isEmpty());
        assertTrue(contacts("gc_dv", "TABLE").isEmpty(), "TABLE stands for a view too");
        assertTrue(contacts("gc_dv", "VIEW").isEmpty());
        assertEquals("SQL compilation error:\nTable 'TEST_DB.TEST_SCHEMA.GC_NONE' does not exist or not authorized."
            + " Your primary role SYSADMIN must have at least one privilege granted on TABLE "
            + "TEST_DB.TEST_SCHEMA.GC_NONE.", StatementAnswers.refusalOf(engine,
            "SELECT * FROM TABLE(SNOWFLAKE.CORE.GET_CONTACTS('gc_none', 'TABLE'))"));
        assertEquals("SQL compilation error:\nView 'TEST_DB.TEST_SCHEMA.GC_NONE' does not exist or not authorized."
            + " Your primary role SYSADMIN must have at least one privilege granted on TABLE "
            + "TEST_DB.TEST_SCHEMA.GC_NONE.", StatementAnswers.refusalOf(engine,
            "SELECT * FROM TABLE(SNOWFLAKE.CORE.GET_CONTACTS('gc_none', 'VIEW'))"));
    }
}
