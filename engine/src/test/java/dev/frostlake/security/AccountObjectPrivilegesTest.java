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

import org.junit.jupiter.api.Test;

/**
 * The privileges the account's own objects ask (documented). Creating one needs its privilege on the account, or
 * ACCOUNTADMIN for a resource monitor and a connection; changing, replacing or dropping one needs OWNERSHIP of it.
 */
public class AccountObjectPrivilegesTest extends UnprivilegedRoleTestSupport {

    /** Asserts a CREATE refused until its privilege on the account is granted, and what R1 made its own to change. */
    private void assertCreatedWith(final String privilege, final String create, final String... changes) {
        as("R1");
        assertNeedsOnAccount(privilege, create);
        prepare("GRANT " + privilege + " ON ACCOUNT TO ROLE r1");
        run(create);
        run(changes);
        prepare("REVOKE " + privilege + " ON ACCOUNT FROM ROLE r1");
        assertNeedsOnAccount(privilege, create);
    }

    private void assertNeedsOwnership(final String kind, final String name, final String... statements) {
        as("R1");
        for (final String sql : statements) {
            assertNeeds("OWNERSHIP", kind, name, name, sql);
        }
    }

    @Test
    public void aDatabaseAndAWarehouseAskTheirCreation() {
        assertCreatedWith("CREATE DATABASE", "CREATE DATABASE own_d", "DROP DATABASE own_d");
        assertCreatedWith("CREATE WAREHOUSE", "CREATE WAREHOUSE own_w",
            "CREATE OR REPLACE WAREHOUSE own_w", "DROP WAREHOUSE own_w");
        prepare("CREATE WAREHOUSE w", "GRANT CREATE WAREHOUSE ON ACCOUNT TO ROLE r1");
        assertNeedsOwnership("WAREHOUSE", "W", "CREATE OR REPLACE WAREHOUSE w");
        prepare("GRANT ROLE SYSADMIN TO USER u");
        as("SYSADMIN");
        run("CREATE DATABASE admin_d", "CREATE WAREHOUSE admin_w");
    }

    @Test
    public void aSharesOwnerChangesIt() {
        assertCreatedWith("CREATE SHARE", "CREATE SHARE own_s",
            "ALTER SHARE own_s SET COMMENT = 'c'", "CREATE OR REPLACE SHARE own_s", "DROP SHARE own_s");
        prepare("CREATE SHARE s", "GRANT CREATE SHARE ON ACCOUNT TO ROLE r1");
        assertNeedsOwnership("SHARE", "S", "ALTER SHARE s SET COMMENT = 'c'", "CREATE OR REPLACE SHARE s",
            "DROP SHARE s");
    }

    @Test
    public void anExternalVolumesOwnerChangesIt() {
        final String locations = " STORAGE_LOCATIONS = ((NAME = 'a' STORAGE_PROVIDER = 'S3' STORAGE_BASE_URL = "
            + "'s3://b/' STORAGE_AWS_ROLE_ARN = 'arn:aws:iam::123456789012:role/r'))";
        assertCreatedWith("CREATE EXTERNAL VOLUME", "CREATE EXTERNAL VOLUME own_v" + locations,
            "ALTER EXTERNAL VOLUME own_v SET COMMENT = 'c'", "DROP EXTERNAL VOLUME own_v",
            "UNDROP EXTERNAL VOLUME own_v", "DROP EXTERNAL VOLUME own_v");
        prepare("CREATE EXTERNAL VOLUME v" + locations, "GRANT CREATE EXTERNAL VOLUME ON ACCOUNT TO ROLE r1");
        assertNeedsOwnership("EXTERNAL_VOLUME", "V", "ALTER EXTERNAL VOLUME v SET COMMENT = 'c'",
            "CREATE OR REPLACE EXTERNAL VOLUME v" + locations, "DROP EXTERNAL VOLUME v");
        prepare("DROP EXTERNAL VOLUME v");
        assertNeedsOwnership("EXTERNAL_VOLUME", "V", "UNDROP EXTERNAL VOLUME v");
        asSystem();
        run("UNDROP EXTERNAL VOLUME v");
    }

    @Test
    public void failoverAndReplicationGroupsAskTheirOwnCreation() {
        final String tail = " OBJECT_TYPES = ROLES ALLOWED_ACCOUNTS = myorg.other";
        assertCreatedWith("CREATE FAILOVER GROUP", "CREATE FAILOVER GROUP own_f" + tail, "DROP FAILOVER GROUP own_f");
        assertCreatedWith("CREATE REPLICATION GROUP", "CREATE REPLICATION GROUP own_g" + tail,
            "DROP REPLICATION GROUP own_g");
        prepare("CREATE FAILOVER GROUP f" + tail, "CREATE REPLICATION GROUP g" + tail);
        assertNeedsOwnership("FAILOVER_GROUP", "F", "ALTER FAILOVER GROUP f RENAME TO f2", "DROP FAILOVER GROUP f");
        assertNeedsOwnership("REPLICATION_GROUP", "G", "ALTER REPLICATION GROUP g RENAME TO g2",
            "DROP REPLICATION GROUP g");
    }

    @Test
    public void theAdministratorsAloneCreateMonitorsAndConnections() {
        run("CREATE RESOURCE MONITOR m WITH CREDIT_QUOTA = 5", "CREATE CONNECTION c");
        as("R1");
        assertNeedsAdministrator("CREATE RESOURCE MONITOR m2 WITH CREDIT_QUOTA = 5");
        assertNeedsOwnership("RESOURCE_MONITOR", "M", "ALTER RESOURCE MONITOR m SET CREDIT_QUOTA = 6",
            "DROP RESOURCE MONITOR m");
        assertNeedsAdministrator("CREATE CONNECTION c2");
        assertNeedsAdministrator("ALTER CONNECTION c SET COMMENT = 'x'");
        assertNeedsAdministrator("COMMENT ON CONNECTION c IS 'x'");
        assertNeedsAdministrator("DROP CONNECTION c");
        prepare("GRANT ROLE ACCOUNTADMIN TO USER u");
        as("ACCOUNTADMIN");
        run("CREATE OR REPLACE RESOURCE MONITOR m WITH CREDIT_QUOTA = 5", "DROP RESOURCE MONITOR m",
            "CREATE CONNECTION c2", "ALTER CONNECTION c SET COMMENT = 'x'", "DROP CONNECTION c");
    }

    @Test
    public void aComputePoolIsOperatedModifiedAndOwned() {
        final String tail = " MIN_NODES = 1 MAX_NODES = 1 INSTANCE_FAMILY = CPU_X64_XS";
        assertCreatedWith("CREATE COMPUTE POOL", "CREATE COMPUTE POOL own_p" + tail,
            "ALTER COMPUTE POOL own_p SUSPEND", "ALTER COMPUTE POOL own_p SET COMMENT = 'c'",
            "DROP COMPUTE POOL own_p");
        prepare("CREATE COMPUTE POOL p" + tail);
        assertNeedsOwnership("COMPUTE_POOL", "P", "DROP COMPUTE POOL p");
        assertNeeds("OPERATE", "COMPUTE_POOL", "P", "P", "ALTER COMPUTE POOL p SUSPEND");
        assertNeeds("MODIFY", "COMPUTE_POOL", "P", "P", "ALTER COMPUTE POOL p SET COMMENT = 'c'");
        prepare("GRANT OPERATE ON COMPUTE POOL p TO ROLE r1");
        run("ALTER COMPUTE POOL p SUSPEND", "ALTER COMPUTE POOL p RESUME");
        assertNeeds("MODIFY", "COMPUTE_POOL", "P", "P", "ALTER COMPUTE POOL p SET COMMENT = 'c'");
        prepare("GRANT MODIFY ON COMPUTE POOL p TO ROLE r1");
        run("ALTER COMPUTE POOL p SET COMMENT = 'c'");
        assertNeedsOwnership("COMPUTE_POOL", "P", "DROP COMPUTE POOL p");
        // A pool made anew under the name inherits none of the old one's grants.
        prepare("DROP COMPUTE POOL p", "CREATE COMPUTE POOL p" + tail);
        assertNeeds("OPERATE", "COMPUTE_POOL", "P", "P", "ALTER COMPUTE POOL p SUSPEND");
        prepare("GRANT OWNERSHIP ON COMPUTE POOL p TO ROLE r1");
        run("DROP COMPUTE POOL p");
    }

    @Test
    public void aRoleIsItsOwnersToRenameAndComment() {
        run("CREATE ROLE other");
        assertNeedsOwnership("ROLE", "OTHER", "ALTER ROLE other RENAME TO other2",
            "ALTER ROLE other SET COMMENT = 'c'", "ALTER ROLE other UNSET COMMENT", "COMMENT ON ROLE other IS 'c'");
        prepare("CREATE ROLE owning", "GRANT OWNERSHIP ON ROLE other TO ROLE owning", "GRANT ROLE owning TO ROLE r1");
        run("ALTER ROLE other SET COMMENT = 'c'", "COMMENT ON ROLE other IS 'd'", "ALTER ROLE other RENAME TO other2");
    }

    @Test
    public void aDatabaseRoleIsItsOwnersToChange() {
        run("CREATE DATABASE ROLE d.dr", "GRANT ROLE r1 TO USER u");
        as("R1");
        assertNeeds("CREATE DATABASE ROLE", "DATABASE", "D", "D", "CREATE DATABASE ROLE d.own");
        for (final String sql : new String[] {"ALTER DATABASE ROLE d.dr SET COMMENT = 'c'",
            "ALTER DATABASE ROLE d.dr RENAME TO d.dr2", "DROP DATABASE ROLE d.dr"}) {
            assertNeeds("OWNERSHIP", "DATABASE_ROLE", "DR", "D.DR", sql);
        }
        prepare("GRANT CREATE DATABASE ROLE ON DATABASE d TO ROLE r1");
        assertNeeds("OWNERSHIP", "DATABASE_ROLE", "DR", "D.DR", "CREATE OR REPLACE DATABASE ROLE d.dr");
        run("CREATE DATABASE ROLE d.own", "ALTER DATABASE ROLE d.own SET COMMENT = 'c'",
            "CREATE OR REPLACE DATABASE ROLE d.own", "DROP DATABASE ROLE d.own");
    }

    @Test
    public void aNetworkPolicyIsCreatedOwnedAndAttached() {
        assertCreatedWith("CREATE NETWORK POLICY", "CREATE NETWORK POLICY own_n ALLOWED_IP_LIST = ('1.1.1.1')",
            "ALTER NETWORK POLICY own_n SET COMMENT = 'c'", "DROP NETWORK POLICY own_n");
        prepare("CREATE NETWORK POLICY n ALLOWED_IP_LIST = ('0.0.0.0/0')", "CREATE USER other",
            "GRANT CREATE NETWORK POLICY ON ACCOUNT TO ROLE r1");
        assertNeedsOwnership("NETWORK_POLICY", "N", "ALTER NETWORK POLICY n SET ALLOWED_IP_LIST = ('2.2.2.2')",
            "ALTER NETWORK POLICY n RENAME TO n2", "CREATE OR ALTER NETWORK POLICY n ALLOWED_IP_LIST = ('2.2.2.2')",
            "DROP NETWORK POLICY n");
        assertNeedsOnAccount("ATTACH POLICY", "ALTER ACCOUNT SET NETWORK_POLICY = n");
        assertNeedsOnAccount("ATTACH POLICY", "ALTER ACCOUNT UNSET NETWORK_POLICY");
        assertNeeds("MODIFY", "USER", "OTHER", "OTHER", "ALTER USER other SET NETWORK_POLICY = n");
        assertNeeds("MODIFY", "USER", "OTHER", "OTHER", "ALTER USER other UNSET NETWORK_POLICY");
        prepare("GRANT ROLE SECURITYADMIN TO USER u");
        as("SECURITYADMIN");
        run("ALTER ACCOUNT SET NETWORK_POLICY = n", "ALTER ACCOUNT UNSET NETWORK_POLICY");
    }

    @Test
    public void aSignInPolicyIsAppliedWithItsKindsPrivilege() {
        run("CREATE USER other", "CREATE PASSWORD POLICY pp", "CREATE SESSION POLICY sp",
            "CREATE AUTHENTICATION POLICY ap");
        final String[][] policies = {{"PASSWORD", "pp"}, {"SESSION", "sp"}, {"AUTHENTICATION", "ap"}};
        for (final String[] policy : policies) {
            final String apply = "APPLY " + policy[0] + " POLICY";
            as("R1");
            assertNeedsOnAccount(apply, "ALTER ACCOUNT SET " + policy[0] + " POLICY d.s." + policy[1]);
            assertNeedsOnAccount(apply, "ALTER ACCOUNT UNSET " + policy[0] + " POLICY");
            assertNeeds(apply, "USER", "OTHER", "OTHER",
                "ALTER USER other SET " + policy[0] + " POLICY d.s." + policy[1]);
            assertNeeds(apply, "USER", "OTHER", "OTHER", "ALTER USER other UNSET " + policy[0] + " POLICY");
            prepare("GRANT " + apply + " ON USER other TO ROLE r1");
            run("ALTER USER other SET " + policy[0] + " POLICY d.s." + policy[1],
                "ALTER USER other UNSET " + policy[0] + " POLICY");
            assertNeedsOnAccount(apply, "ALTER ACCOUNT SET " + policy[0] + " POLICY d.s." + policy[1]);
            prepare("GRANT " + apply + " ON ACCOUNT TO ROLE r1");
            run("ALTER ACCOUNT SET " + policy[0] + " POLICY d.s." + policy[1],
                "ALTER ACCOUNT UNSET " + policy[0] + " POLICY");
        }
    }

    @Test
    public void aUserIsItsOwnersToReplaceAndComment() {
        run("CREATE USER other", "GRANT CREATE USER ON ACCOUNT TO ROLE r1");
        assertNeedsOwnership("USER", "OTHER", "CREATE OR REPLACE USER other");
        assertNeeds("MODIFY", "USER", "OTHER", "OTHER", "COMMENT ON USER other IS 'c'");
        run("CREATE USER made", "COMMENT ON USER made IS 'c'", "CREATE OR REPLACE USER made");
    }

    @Test
    public void checksAreOffWithSecurity() {
        as("R1");
        engine.getSessionContext().setSecurityEnabled(false);
        run("CREATE DATABASE free", "CREATE SHARE free", "CREATE RESOURCE MONITOR free WITH CREDIT_QUOTA = 1",
            "CREATE CONNECTION free", "DROP SHARE free", "DROP DATABASE free", "UNDROP DATABASE free");
    }
}
