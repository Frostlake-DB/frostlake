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

package dev.frostlake.console;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Tests for the JDBC console client: constructing it opens the connection the URL names.
 * Driving the REPL itself needs an interactive terminal.
 */
public class JdbcConsoleClientTest {
    private static final Logger logger = LoggerFactory.getLogger(JdbcConsoleClientTest.class);

    @Test
    public void testJdbcConsoleClientConnectsInProcess() {
        logger.info("The console client connects through the in-process driver URL");
        assertDoesNotThrow(new Executable() {
            @Override
            public void execute() {
                new JdbcConsoleClient("jdbc:frostlake:direct:jdbc_console_client_test");
            }
        });
    }

    @Test
    public void testJdbcConsoleClientRefusesAnUnknownUrl() {
        logger.info("A URL no driver accepts fails construction with the connect message");
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                new JdbcConsoleClient("jdbc:nosuchdriver:x");
            }
        });
        assertEquals("Failed to connect to database: No suitable driver found for jdbc:nosuchdriver:x",
            refused.getMessage());
    }
}
