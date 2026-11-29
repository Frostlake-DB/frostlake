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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.metastore.model.User;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

/**
 * A user's password is kept as a salted hash, in the catalog and in the snapshot written of it: the password is
 * found in neither, a restored catalog still tells the right password from a wrong one and still refuses a
 * password its policy's history holds, a snapshot written before passwords were hashed is read, and the query
 * history lists the statements that set the password without it.
 */
public class PasswordStorageTest {

    private static final String FIRST = "First-Passw0rd-417";
    private static final String SECOND = "Second-Passw0rd-852";

    @TempDir
    private Path dataDir;

    private EngineConfig config;

    @BeforeEach
    public void configure() {
        config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_PERSISTENCE_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_PERSISTENCE_DIRECTORY, dataDir.toString());
        config.setProperty(EngineConfig.PROP_PERSISTENCE_AUTO_SAVE, "false");
    }

    private List<Path> filesHolding(final String text) throws IOException {
        final byte[] sought = text.getBytes(StandardCharsets.UTF_8);
        final List<Path> holding = new ArrayList<>();
        Files.walkFileTree(dataDir, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(final Path file, final BasicFileAttributes attributes)
                    throws IOException {
                if (holds(Files.readAllBytes(file), sought)) {
                    holding.add(file);
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return holding;
    }

    private static boolean holds(final byte[] bytes, final byte[] sought) {
        for (int at = 0; at + sought.length <= bytes.length; at++) {
            int matched = 0;
            while (matched < sought.length && bytes[at + matched] == sought[matched]) {
                matched++;
            }
            if (matched == sought.length) {
                return true;
            }
        }
        return false;
    }

    @Test
    public void aHashTellsItsPasswordFromAnother() {
        final String kept = PasswordHash.of(FIRST);
        assertFalse(kept.contains(FIRST));
        assertNotEquals(kept, PasswordHash.of(FIRST), "each hash has a salt of its own");
        assertTrue(PasswordHash.matches(kept, FIRST));
        assertFalse(PasswordHash.matches(kept, SECOND));
        assertFalse(PasswordHash.matches(kept, null));
        assertFalse(PasswordHash.matches(null, FIRST));
        assertFalse(PasswordHash.matches(FIRST, FIRST), "a text that is no hash matches nothing");
    }

    @Test
    public void aPasswordWrittenBeforeHashingIsHashedAsItIsRead() {
        final String kept = PasswordHash.ofKept(FIRST);
        assertTrue(PasswordHash.matches(kept, FIRST));
        assertEquals(kept, PasswordHash.ofKept(kept), "a hash is kept as it is");
        assertNull(PasswordHash.ofKept(null));
        final User restored = new User("OLD", FIRST, null);
        assertTrue(restored.passwordIs(FIRST));
        assertNotEquals(FIRST, restored.getPassword());
    }

    @Test
    public void theCatalogAndItsSnapshotHoldNoPassword() throws IOException {
        final DatabaseEngine first = new DatabaseEngine(config);
        first.execute("CREATE USER STORED_U PASSWORD = '" + FIRST + "'");
        first.execute("ALTER USER STORED_U SET PASSWORD = '" + SECOND + "'");
        final User user = first.getCatalog().getUser("STORED_U");
        assertNotEquals(SECOND, user.getPassword());
        assertEquals(1, user.getPreviousPasswords().size());
        assertNotEquals(FIRST, user.getPreviousPasswords().get(0));
        first.shutdown();
        assertEquals(new ArrayList<Path>(), filesHolding(FIRST));
        assertEquals(new ArrayList<Path>(), filesHolding(SECOND));

        final DatabaseEngine second = new DatabaseEngine(config);
        try {
            assertNotNull(PasswordSignIn.userFor(second.getCatalog(), "stored_u", SECOND));
            assertNull(PasswordSignIn.userFor(second.getCatalog(), "stored_u", FIRST));
            final User restored = second.getCatalog().getUser("STORED_U");
            assertTrue(restored.usedBefore(FIRST, 5), "the history is restored");
            assertFalse(restored.usedBefore(FIRST, 0));
        } finally {
            second.shutdown();
        }
    }

    @Test
    public void thePolicysHistoryStillRefusesAPasswordHeldBefore() {
        config.setProperty(EngineConfig.PROP_PERSISTENCE_ENABLED, "false");
        final DatabaseEngine engine = new DatabaseEngine(config);
        try {
            engine.execute("CREATE DATABASE PW_DB");
            engine.execute("CREATE PASSWORD POLICY PW_DB.PUBLIC.PP PASSWORD_HISTORY = 5");
            engine.execute("CREATE USER HIST_U PASSWORD = '" + FIRST + "'");
            engine.execute("ALTER USER HIST_U SET PASSWORD POLICY PW_DB.PUBLIC.PP");
            engine.execute("ALTER USER HIST_U SET PASSWORD = '" + SECOND + "'");
            final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
                @Override
                public void execute() {
                    engine.execute("ALTER USER HIST_U SET PASSWORD = '" + FIRST + "'");
                }
            });
            assertTrue(refused.getMessage().contains("PRIOR_USE"), refused.getMessage());
        } finally {
            engine.shutdown();
        }
    }

    @Test
    public void theQueryHistoryListsNoPassword() {
        config.setProperty(EngineConfig.PROP_PERSISTENCE_ENABLED, "false");
        final DatabaseEngine engine = new DatabaseEngine(config);
        try {
            engine.execute("CREATE DATABASE PW_DB");
            engine.execute("CREATE USER LISTED_U PASSWORD = '" + FIRST + "'");
            engine.execute("CREATE SECRET PW_DB.PUBLIC.SEC TYPE = GENERIC_STRING SECRET_STRING = '" + SECOND + "'");
            final ExecutionResult history = engine.execute("SELECT QUERY_TEXT FROM"
                + " TABLE(PW_DB.INFORMATION_SCHEMA.QUERY_HISTORY()) WHERE QUERY_TEXT ILIKE 'CREATE USER%'"
                + " OR QUERY_TEXT ILIKE 'CREATE SECRET%' ORDER BY START_TIME");
            assertEquals(2, history.getResultSets().get(0).getRows().size());
            assertEquals("CREATE USER LISTED_U PASSWORD = '☺☺☺☺☺'",
                history.getResultSets().get(0).getRows().get(0).getValue(0));
            assertEquals("CREATE SECRET PW_DB.PUBLIC.SEC TYPE = GENERIC_STRING SECRET_STRING ="
                + " '☺☺☺☺☺'", history.getResultSets().get(0).getRows().get(1).getValue(0));
        } finally {
            engine.shutdown();
        }
    }
}
