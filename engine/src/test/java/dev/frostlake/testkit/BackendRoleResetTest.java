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

package dev.frostlake.testkit;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** A case that leaves its session under another role leaves it to no other case, on any of the engine's transports. */
public class BackendRoleResetTest {

    private static final String ROLES = "SELECT CURRENT_ROLE() || ' ' || CURRENT_SECONDARY_ROLES()";

    private static void assertRolesGivenBack(final Backend backend) throws Exception {
        try {
            backend.resetContext();
            final String opened = read(backend);
            assertNull(backend.execute("USE ROLE PUBLIC").getErrorMessage());
            assertNull(backend.execute("USE SECONDARY ROLES ALL").getErrorMessage());
            assertEquals("PUBLIC", read(backend).substring(0, 6));
            backend.resetContext();
            assertEquals(opened, read(backend), backend.name());
        } finally {
            backend.close();
        }
    }

    private static String read(final Backend backend) throws Exception {
        return backend.execute(ROLES).getRows().get(0).get(0);
    }

    @Test
    public void theEmbeddedEngineGivesTheRolesBack() throws Exception {
        assertRolesGivenBack(new EngineBackend());
    }

    @Test
    public void theDriversConnectionGivesTheRolesBack() throws Exception {
        assertRolesGivenBack(JsonSuiteTest.jdbcBackend("role_reset_" + System.nanoTime()));
    }

    @Test
    public void theServersSessionGivesTheRolesBack() throws Exception {
        assertRolesGivenBack(new HttpBackend(null));
    }
}
