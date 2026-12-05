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

package dev.frostlake.security;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An INFORMATION_SCHEMA view lists the objects the rights of the statement reading it reach: a privilege on the object,
 * through a role or a database role, and USAGE on its database and schema. The rights are worked out once for all the
 * objects one view lists, and afresh for every view and every statement, so a grant made between two statements shows
 * in the second, and a procedure that runs with its owner's rights lists what the owner reaches. Engine only: the live
 * account allows no CREATE ROLE, CREATE USER or GRANT.
 */
public class InformationSchemaListingRightsTest {

    private static final String LISTED = "SELECT table_schema || '.' || table_name FROM lr.INFORMATION_SCHEMA.TABLES"
        + " WHERE table_schema IN ('USED_S', 'UNUSED_S') ORDER BY 1";

    private DatabaseEngine engine;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        engine.setCurrentRole("SYSADMIN");
        engine.execute("CREATE DATABASE lr");
        engine.execute("CREATE SCHEMA lr.used_s");
        engine.execute("CREATE SCHEMA lr.unused_s");
        engine.execute("CREATE TABLE lr.used_s.granted (a INT)");
        engine.execute("CREATE TABLE lr.used_s.ungranted (a INT)");
        engine.execute("CREATE TABLE lr.used_s.through_db_role (a INT)");
        engine.execute("CREATE TABLE lr.unused_s.granted_elsewhere (a INT)");
        engine.execute("CREATE ROLE lr_r");
        engine.execute("CREATE USER lr_u");
        engine.execute("GRANT ROLE lr_r TO USER lr_u");
        engine.execute("GRANT USAGE ON DATABASE lr TO ROLE lr_r");
        engine.execute("GRANT USAGE ON SCHEMA lr.used_s TO ROLE lr_r");
        engine.execute("GRANT SELECT ON TABLE lr.used_s.granted TO ROLE lr_r");
        engine.execute("GRANT SELECT ON TABLE lr.unused_s.granted_elsewhere TO ROLE lr_r");
        engine.execute("CREATE DATABASE ROLE lr.dr");
        engine.execute("GRANT SELECT ON TABLE lr.used_s.through_db_role TO DATABASE ROLE lr.dr");
        engine.execute("GRANT DATABASE ROLE lr.dr TO ROLE lr_r");
        engine.execute("""
            CREATE PROCEDURE lr.used_s.owners_listing() RETURNS STRING LANGUAGE SQL EXECUTE AS OWNER AS $$
            BEGIN
              RETURN (SELECT LISTAGG(table_schema || '.' || table_name, ' ; ')
                  WITHIN GROUP (ORDER BY table_schema, table_name)
                FROM lr.INFORMATION_SCHEMA.TABLES WHERE table_schema IN ('USED_S', 'UNUSED_S'));
            END
            $$""");
        engine.execute("GRANT USAGE ON PROCEDURE lr.used_s.owners_listing() TO ROLE lr_r");
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    /** A query's rows, each one's values joined by '|', and the rows joined by " ; ". */
    private String rows(final String sql) {
        final StringBuilder out = new StringBuilder();
        for (final Row row : engine.executeQuery(sql).getRows()) {
            out.append(out.length() > 0 ? " ; " : "");
            for (int i = 0; i < row.size(); i++) {
                out.append(i > 0 ? "|" : "").append(row.getValue(i));
            }
        }
        return out.toString();
    }

    private void asRole() {
        engine.getSessionContext().clearActiveRoles();
        engine.setCurrentUser("LR_U");
        engine.execute("USE ROLE lr_r");
    }

    private void asSysadmin() {
        engine.setCurrentUser("SYSTEM");
        engine.execute("USE ROLE SYSADMIN");
    }

    @Test
    public void aViewListsWhatTheRolesAndTheirDatabaseRolesReachInContainersTheyUse() {
        asRole();
        assertEquals("USED_S.GRANTED ; USED_S.THROUGH_DB_ROLE", rows(LISTED));
    }

    @Test
    public void aGrantMadeBetweenTwoStatementsShowsInTheSecondListing() {
        asRole();
        assertEquals("USED_S.GRANTED ; USED_S.THROUGH_DB_ROLE", rows(LISTED));
        asSysadmin();
        engine.execute("GRANT SELECT ON TABLE lr.used_s.ungranted TO ROLE lr_r");
        engine.execute("GRANT USAGE ON SCHEMA lr.unused_s TO ROLE lr_r");
        asRole();
        assertEquals("UNUSED_S.GRANTED_ELSEWHERE ; USED_S.GRANTED ; USED_S.THROUGH_DB_ROLE ; USED_S.UNGRANTED",
            rows(LISTED));
        asSysadmin();
        engine.execute("REVOKE DATABASE ROLE lr.dr FROM ROLE lr_r");
        asRole();
        assertEquals("UNUSED_S.GRANTED_ELSEWHERE ; USED_S.GRANTED ; USED_S.UNGRANTED", rows(LISTED));
    }

    @Test
    public void severalViewsReadInOneStatementEachListWhatTheRightsReach() {
        asRole();
        assertEquals("2|1|2", rows("""
            SELECT (SELECT COUNT(*) FROM lr.INFORMATION_SCHEMA.TABLES WHERE table_schema IN ('USED_S', 'UNUSED_S')),
                   (SELECT COUNT(*) FROM lr.INFORMATION_SCHEMA.SCHEMATA WHERE schema_name IN ('USED_S', 'UNUSED_S')),
                   (SELECT COUNT(*) FROM lr.INFORMATION_SCHEMA.COLUMNS WHERE table_schema IN ('USED_S', 'UNUSED_S'))
            """));
    }

    @Test
    public void anOwnersRightsProcedureListsWhatItsOwnerReaches() {
        asRole();
        assertEquals("USED_S.GRANTED ; USED_S.THROUGH_DB_ROLE", rows(LISTED));
        assertEquals("UNUSED_S.GRANTED_ELSEWHERE ; USED_S.GRANTED ; USED_S.THROUGH_DB_ROLE ; USED_S.UNGRANTED",
            rows("CALL lr.used_s.owners_listing()"));
        assertEquals("USED_S.GRANTED ; USED_S.THROUGH_DB_ROLE", rows(LISTED));
    }
}
