/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.frostlake.replication;

import static dev.frostlake.replication.ReplicationAccounts.assertEngineAnswer;

import dev.frostlake.DatabaseEngine;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A primary database is not dropped, and not replaced, while a secondary database of it is there, in its own account
 * or in another one of the process; once the secondaries are dropped it is (documented). And SHOW REPLICATION
 * DATABASES lists a database to a role that holds a privilege on it, with what it is linked to (documented). The
 * sentences are the engine's own.
 */
public class PrimaryWithSecondariesTest {

    private static final String NAMES =
        "SHOW REPLICATION DATABASES ->> SELECT \"account_name\", \"name\", \"is_primary\" FROM $1";

    private DatabaseEngine primary;
    private DatabaseEngine secondary;

    @BeforeEach
    public void setUp() {
        primary = ReplicationAccounts.account("ORG7", "ACC1", "LOC71");
        secondary = ReplicationAccounts.account("ORG7", "ACC2", "LOC72");
        primary.execute("CREATE DATABASE sales");
        primary.execute("ALTER DATABASE sales ENABLE REPLICATION TO ACCOUNTS org7.acc2");
    }

    @AfterEach
    public void tearDown() {
        primary.shutdown();
        secondary.shutdown();
    }

    private static String held(final String by) {
        return "REFUSED Database 'SALES' cannot be dropped: it is the primary of the secondary database '" + by + "'.";
    }

    @Test
    public void aSecondaryInAnotherAccountHoldsItsPrimary() {
        secondary.execute("CREATE DATABASE copy AS REPLICA OF org7.acc1.sales");
        final String held = held("ORG7.ACC2.COPY");
        assertEngineAnswer(held, primary, "DROP DATABASE sales");
        assertEngineAnswer(held, primary, "DROP DATABASE IF EXISTS sales CASCADE");
        assertEngineAnswer(held, primary, "CREATE OR REPLACE DATABASE sales");
        // Disabling replication leaves the secondary database where it is.
        primary.execute("ALTER DATABASE sales DISABLE REPLICATION");
        assertEngineAnswer(held, primary, "DROP DATABASE sales");
        // A secondary database is dropped at any time (documented).
        assertEngineAnswer("COPY successfully dropped.", secondary, "DROP DATABASE copy");
        assertEngineAnswer("SALES successfully dropped.", primary, "DROP DATABASE sales");
    }

    @Test
    public void aSecondaryInTheSameAccountHoldsItsPrimary() {
        primary.execute("CREATE DATABASE own_copy AS REPLICA OF org7.acc1.sales");
        assertEngineAnswer(held("ORG7.ACC1.OWN_COPY"), primary, "DROP DATABASE sales");
        assertEngineAnswer("OWN_COPY successfully dropped.", primary, "DROP DATABASE own_copy");
        assertEngineAnswer("Database SALES successfully created.", primary, "CREATE OR REPLACE DATABASE sales");
        assertEngineAnswer("SALES successfully dropped.", primary, "DROP DATABASE sales");
    }

    @Test
    public void whatNamesAnotherPrimaryHoldsNothing() {
        primary.execute("CREATE DATABASE other");
        primary.execute("ALTER DATABASE other ENABLE REPLICATION TO ACCOUNTS org7.acc2");
        secondary.execute("CREATE DATABASE copy AS REPLICA OF org7.acc1.other");
        secondary.execute("CREATE DATABASE sales AS REPLICA OF org7.acc9.sales");
        assertEngineAnswer("SALES successfully dropped.", primary, "DROP DATABASE sales");
    }

    @Test
    public void theListingShowsWhatTheRoleHoldsAPrivilegeOn() {
        secondary.execute("CREATE DATABASE copy AS REPLICA OF org7.acc1.sales");
        primary.execute("CREATE DATABASE other");
        primary.execute("ALTER DATABASE other ENABLE REPLICATION TO ACCOUNTS org7.acc2");
        for (final String statement : new String[] {"CREATE ROLE looks", "CREATE USER u DEFAULT_SECONDARY_ROLES = ()",
            "GRANT ROLE looks TO USER u"}) {
            primary.execute(statement);
        }
        final String all = "ACC1|OTHER|true ;; ACC1|SALES|true ;; ACC2|COPY|false";
        assertEngineAnswer(all, primary, NAMES + " ORDER BY 1, 2");
        become("U", "LOOKS");
        assertEngineAnswer("", primary, "SHOW REPLICATION DATABASES");
        become("SYSTEM", "SYSADMIN");
        primary.execute("GRANT MONITOR ON DATABASE sales TO ROLE looks");
        become("U", "LOOKS");
        assertEngineAnswer("ACC1|SALES|true ;; ACC2|COPY|false", primary, NAMES + " ORDER BY 1, 2");
        become("SYSTEM", "SYSADMIN");
        primary.execute("GRANT MANAGE GRANTS ON ACCOUNT TO ROLE looks");
        become("U", "LOOKS");
        assertEngineAnswer(all, primary, NAMES + " ORDER BY 1, 2");
    }

    private void become(final String user, final String role) {
        primary.getSessionContext().clearActiveRoles();
        primary.setCurrentUser(user);
        primary.setCurrentRole(role);
    }
}
