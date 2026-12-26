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
import dev.frostlake.storage.ResultSet;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.function.Executable;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An engine with a database D, a schema S and a role R1 its user U holds, which owns nothing: USAGE on the database
 * and the schema is all it is granted. The user puts no secondary role in use, so a refusal names the primary role
 * alone. {@link #as} moves the session between U with one role and the engine's own user, which every check lets by.
 */
abstract class UnprivilegedRoleTestSupport {

    protected DatabaseEngine engine;
    private String systemRole;

    @BeforeEach
    public void startEngine() {
        engine = new DatabaseEngine();
        systemRole = engine.getSessionContext().getCurrentRole();
        run("CREATE DATABASE d", "CREATE SCHEMA d.s", "CREATE ROLE r1", "CREATE USER u DEFAULT_SECONDARY_ROLES = ()",
            "GRANT ROLE r1 TO USER u", "GRANT USAGE ON DATABASE d TO ROLE r1", "GRANT USAGE ON SCHEMA d.s TO ROLE r1",
            "USE SCHEMA d.s");
    }

    @AfterEach
    public void stopEngine() {
        if (engine != null) {
            engine.shutdown();
        }
    }

    /** The session as the user U with one role alone, in the schema D.S. */
    protected void as(final String role) {
        become("U", role);
    }

    /** The session as the engine's own user, in the schema D.S. */
    protected void asSystem() {
        become("SYSTEM", systemRole);
    }

    protected void become(final String user, final String role) {
        engine.getSessionContext().clearActiveRoles();
        engine.setCurrentUser(user);
        engine.setCurrentRole(role);
    }

    protected void run(final String... statements) {
        for (final String sql : statements) {
            engine.execute(sql);
        }
    }

    /** Runs statements as the engine's own user, then gives the session back to U with R1. */
    protected void prepare(final String... statements) {
        asSystem();
        run(statements);
        as("R1");
    }

    protected String refusal(final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        }, sql).getMessage();
    }

    /** Asserts a statement refused for a privilege on an object: the kind reads as compute_pool and COMPUTE POOL. */
    protected void assertNeeds(final String privilege, final String kind, final String name, final String fullName,
                               final String sql) {
        if ("DYNAMIC_TABLE".equals(kind)) {
            // A dynamic table's grants are a table's.
            assertNeeds(privilege, "DYNAMIC TABLE", "TABLE", name, fullName, sql);
            return;
        }
        assertNeeds(privilege, kind, kind.replace('_', ' '), name, fullName, sql);
    }

    /** Asserts a statement refused as over an object that is not there, which R1 holds no privilege on. */
    protected void assertHidden(final String noun, final String grantedKind, final String name, final String sql) {
        assertEquals("SQL compilation error:\n" + noun + " '" + name + "' does not exist or not authorized. Your primary "
            + "role R1 must have at least one privilege granted on " + grantedKind + " " + name + ".", refusal(sql), sql);
    }

    /** Asserts a statement refused for a name that an object R1 holds no privilege on has, the kind being the new one's. */
    protected void assertTakenByHidden(final String kind, final String name, final String sql) {
        assertEquals("SQL compilation error:\n" + kind + " '" + name + "' already exists, but current role has no "
            + "privileges on it. If this is unexpected and you cannot resolve this problem, contact your system "
            + "administrator. ACCOUNTADMIN role may be required to manage the privileges on the object.", refusal(sql),
            sql);
    }

    protected void assertNeeds(final String privilege, final String kind, final String grantedKind, final String name,
                               final String fullName, final String sql) {
        assertEquals("SQL access control error:\nInsufficient privileges to operate on " + kind.toLowerCase(Locale.ROOT)
            + " '" + name + "'. Your primary role R1 must have " + privilege + " granted on "
            + grantedKind + " " + fullName + ".", refusal(sql), sql);
    }

    protected void assertNeedsOnAccount(final String privilege, final String sql) {
        final String account = engine.getCatalog().getAccountLocator();
        assertNeeds(privilege, "ACCOUNT", account, account, sql);
    }

    /** Asserts a statement refused as one the account's administrators alone may run. */
    protected void assertNeedsAdministrator(final String sql) {
        assertEquals("SQL access control error:\nInsufficient privileges to operate on account '"
            + engine.getCatalog().getAccountLocator() + "'.", refusal(sql), sql);
    }

    protected ResultSet query(final String sql) {
        return engine.executeQuery(sql);
    }

    protected String scalar(final String sql) {
        return String.valueOf(query(sql).getRows().get(0).getValues().get(0));
    }
}
