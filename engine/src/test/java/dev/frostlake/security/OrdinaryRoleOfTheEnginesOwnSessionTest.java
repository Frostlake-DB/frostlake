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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A session nobody signed in to does everything in the role it starts with, and only what the role may once it uses an
 * ordinary one.
 */
public class OrdinaryRoleOfTheEnginesOwnSessionTest {

    private DatabaseEngine engine;
    private String account;

    @BeforeEach
    public void startEngine() {
        engine = new DatabaseEngine();
        account = engine.getCatalog().getAccountLocator();
        run("CREATE ROLE r1", "CREATE ROLE other", "CREATE USER u1", "GRANT ROLE r1 TO ROLE SYSADMIN",
            "CREATE NETWORK POLICY np ALLOWED_IP_LIST = ('1.2.3.4')", "USE SECONDARY ROLES NONE", "USE ROLE r1");
    }

    @AfterEach
    public void stopEngine() {
        if (engine != null) {
            engine.shutdown();
        }
    }

    private void run(final String... statements) {
        for (final String sql : statements) {
            engine.execute(sql);
        }
    }

    private String refusal(final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        }, sql).getMessage();
    }

    private void assertAccountAsks(final String privilege, final String sql) {
        assertEquals("SQL access control error:\nInsufficient privileges to operate on account '" + account
            + "'. Your primary role R1 must have " + privilege + " granted on ACCOUNT " + account + ".",
            refusal(sql), sql);
    }

    @Test
    public void anOrdinaryRoleCreatesNothingOnTheAccount() {
        assertAccountAsks("CREATE DATABASE", "CREATE DATABASE d1");
        assertAccountAsks("CREATE WAREHOUSE", "CREATE WAREHOUSE w1");
        assertAccountAsks("CREATE ROLE", "CREATE ROLE r2");
        assertAccountAsks("CREATE USER", "CREATE USER u2");
        assertAccountAsks("CREATE NETWORK POLICY", "CREATE NETWORK POLICY np2 ALLOWED_IP_LIST = ('0.0.0.0/0')");
    }

    @Test
    public void anOrdinaryRoleGrantsItselfNoOther() {
        assertEquals("Grant not executed: Insufficient privileges.", refusal("GRANT ROLE ACCOUNTADMIN TO ROLE r1"));
        assertEquals("Grant not executed: Insufficient privileges.", refusal("GRANT ROLE other TO ROLE r1"));
    }

    @Test
    public void anOrdinaryRoleRenamesNoRoleItDoesNotOwn() {
        assertEquals("SQL access control error:\nInsufficient privileges to operate on role 'OTHER'. Your primary role R1"
            + " must have OWNERSHIP granted on ROLE OTHER.", refusal("ALTER ROLE other RENAME TO mine"));
    }

    @Test
    public void theGrantedPrivilegeIsEnough() {
        run("USE ROLE SYSADMIN", "GRANT CREATE DATABASE ON ACCOUNT TO ROLE r1", "USE ROLE r1", "CREATE DATABASE d1");
        assertEquals("R1", engine.getCatalog().getDatabase("D1").getOwner());
    }

    @Test
    public void theRoleItStartsWithDoesEverything() {
        run("USE ROLE SYSADMIN", "CREATE DATABASE d1", "CREATE WAREHOUSE w1", "CREATE ROLE r2", "CREATE USER u2",
            "GRANT ROLE other TO ROLE r1", "ALTER ROLE other RENAME TO another");
        assertEquals("SYSADMIN", engine.getCatalog().getDatabase("D1").getOwner());
    }
}
