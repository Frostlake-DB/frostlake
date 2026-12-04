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
 * SHOW MANAGED ACCOUNTS reads the scopes, TERSE, HISTORY and the modifiers an account-level listing reads, and answers
 * them as SHOW COMPUTE POOLS does (live-verified): IN ACCOUNT lists the account's own, a name after IN or IN ACCOUNT is
 * an account that does not exist, an organization or a connection asks for a full search path, and any other kind is
 * one no managed account is shown in. The account holds no managed account.
 */
public class ShowManagedAccountsScopeTest extends MeasuredCellsTestSupport {

    private static String missingAccount(final String name) {
        return "REFUSED SQL compilation error: | Account '" + name + "' does not exist or not authorized. Your primary "
            + "role <ROLE> must have at least one privilege granted on ACCOUNT <ACCOUNT>.";
    }

    private static String cannotShow(final String kind) {
        return "REFUSED SQL compilation error: | Unsupported statement type 'Cannot show objects of type MANAGED "
            + "ACCOUNT in " + kind + "'.";
    }

    private static String fullSearchPath(final String name) {
        return "REFUSED SQL compilation error: | Must specify the full search path starting from database for " + name;
    }

    @Test
    public void scopesAreReadAsAnAccountListingReadsThem() {
        actAsAccountAdministrator();
        assertCells(new String[][] {
            {"SHOW MANAGED ACCOUNTS", ""},
            {"SHOW MANAGED ACCOUNTS IN ACCOUNT", ""},
            {"SHOW TERSE MANAGED ACCOUNTS", ""},
            {"SHOW MANAGED ACCOUNTS HISTORY", ""},
            {"SHOW MANAGED ACCOUNTS LIMIT 1", ""},
            {"SHOW MANAGED ACCOUNTS LIMIT 1 FROM 'a'", ""},
            {"SHOW MANAGED ACCOUNTS STARTS WITH 'a'", ""},
            {"SHOW MANAGED ACCOUNTS IN ORGANIZATION x", fullSearchPath("X")},
            {"SHOW MANAGED ACCOUNTS LIKE 'a' IN ORGANIZATION x", fullSearchPath("X")},
            {"SHOW MANAGED ACCOUNTS IN ORGANIZATION a.b", fullSearchPath("B")},
            {"SHOW MANAGED ACCOUNTS IN CONNECTION y", fullSearchPath("Y")},
            {"SHOW MANAGED ACCOUNTS IN ORGANIZATION", missingAccount("ORGANIZATION")},
            {"SHOW MANAGED ACCOUNTS IN ACCOUNT x", missingAccount("X")},
            {"SHOW MANAGED ACCOUNTS IN x", missingAccount("X")},
            {"SHOW MANAGED ACCOUNTS IN a.b", missingAccount("B")},
            {"SHOW MANAGED ACCOUNTS IN ACCOUNT a.b", missingAccount("B")},
            {"SHOW MANAGED ACCOUNTS IN IDENTIFIER('x')", missingAccount("X")},
            {"SHOW MANAGED ACCOUNTS IN APPLICATION", missingAccount("APPLICATION")},
            {"SHOW MANAGED ACCOUNTS IN CLASS", missingAccount("CLASS")},
            {"SHOW MANAGED ACCOUNTS IN DATABASE", cannotShow("DATABASE")},
            {"SHOW MANAGED ACCOUNTS IN DATABASE x", cannotShow("DATABASE")},
            {"SHOW MANAGED ACCOUNTS IN DATABASE a.b", cannotShow("DATABASE")},
            {"SHOW TERSE MANAGED ACCOUNTS IN DATABASE", cannotShow("DATABASE")},
            {"SHOW MANAGED ACCOUNTS IN SCHEMA", cannotShow("SCHEMA")},
            {"SHOW MANAGED ACCOUNTS IN SCHEMA a.b.c", cannotShow("SCHEMA")},
            {"SHOW MANAGED ACCOUNTS IN TABLE", cannotShow("TABLE")},
            {"SHOW MANAGED ACCOUNTS IN TABLE t", cannotShow("TABLE")},
            {"SHOW MANAGED ACCOUNTS IN VIEW v", cannotShow("VIEW")},
            {"SHOW MANAGED ACCOUNTS IN PIPE p", cannotShow("PIPE")},
            {"SHOW MANAGED ACCOUNTS IN APPLICATION a", cannotShow("APPLICATION")},
            {"SHOW MANAGED ACCOUNTS IN APPLICATION PACKAGE p", cannotShow("APPLICATION PACKAGE")},
            {"SHOW MANAGED ACCOUNTS IN CLASS c", cannotShow("CLASS")},
            {"SHOW MANAGED ACCOUNTS IN SERVICE s", cannotShow("SERVICE")},
            {"SHOW MANAGED ACCOUNTS IN FAILOVER GROUP g", cannotShow("FAILOVER GROUP")},
            {"SHOW MANAGED ACCOUNTS IN COMPUTE POOL p", "REFUSED SQL compilation error: | Unsupported statement type "
                + "'Cannot show objects of type Managed account in Compute pool'."},
            {"SHOW MANAGED ACCOUNTS WITH PRIVILEGES USAGE",
                "REFUSED Unsupported feature 'SHOW MANAGED_ACCOUNTS ... WITH PRIVILEGES <>'."},
            {"SHOW MANAGED ACCOUNTS IN ORGANIZATION x junk",
                "REFUSED SQL compilation error: | syntax error line 1 at position 40 unexpected 'junk'."},
        });
    }

    @Test
    public void terseKeepsEveryColumn() {
        actAsAccountAdministrator();
        assertShapes(shape("SHOW MANAGED ACCOUNTS"), "SHOW TERSE MANAGED ACCOUNTS");
    }
}
