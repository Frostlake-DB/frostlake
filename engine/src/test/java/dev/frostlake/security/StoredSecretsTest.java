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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.metastore.model.SecurityObject;
import dev.frostlake.metastore.model.SecurityObjectKind;
import dev.frostlake.persistence.WriteAheadLog;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

/**
 * With {@code secrets.keyFile} naming a key, what an engine writes to disk holds no secret as it was given: a
 * user's password, a secret's value and a stage's credentials are found neither in the write-ahead log nor in a
 * snapshot, an engine with the key replays the log and restores the snapshot to what was set, and one without
 * the key, or with another, does not start on them. Without a key file the log and the secret are written as
 * they are.
 */
public class StoredSecretsTest {

    private static final String PASSWORD = "Stored-Passw0rd-639";
    private static final String SECRET = "stored-secret-value-271";
    private static final String STAGE_KEY = "stored-stage-key-583";

    @TempDir
    private Path work;

    private Path dataDir;
    private Path keyFile;
    private final List<DatabaseEngine> opened = new ArrayList<DatabaseEngine>();

    @BeforeEach
    public void prepare() throws IOException {
        dataDir = Files.createDirectories(work.resolve("data"));
        keyFile = work.resolve("frostlake.key");
        Files.write(keyFile, "a key nobody guesses 7391\n".getBytes(StandardCharsets.UTF_8));
    }

    @AfterEach
    public void shutDown() {
        for (final DatabaseEngine engine : opened) {
            engine.shutdown();
        }
    }

    private EngineConfig config(final Path key) {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_PERSISTENCE_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_PERSISTENCE_DIRECTORY, dataDir.toString());
        config.setProperty(EngineConfig.PROP_PERSISTENCE_AUTO_SAVE, "false");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dataDir.resolve("wal.log").toString());
        if (key != null) {
            config.setProperty(EngineConfig.PROP_SECRETS_KEY_FILE, key.toString());
        }
        return config;
    }

    private DatabaseEngine open(final Path key) {
        final DatabaseEngine engine = new DatabaseEngine(config(key));
        opened.add(engine);
        return engine;
    }

    private static void setSecrets(final DatabaseEngine engine) {
        engine.execute("CREATE DATABASE SEC_DB");
        engine.execute("CREATE TABLE SEC_DB.PUBLIC.T (A INT)");
        engine.execute("INSERT INTO SEC_DB.PUBLIC.T VALUES (1)");
        engine.execute("CREATE USER STORED_U PASSWORD = '" + PASSWORD + "'");
        engine.execute("CREATE SECRET SEC_DB.PUBLIC.S1 TYPE = GENERIC_STRING SECRET_STRING = '" + SECRET + "'");
        engine.execute("CREATE STAGE SEC_DB.PUBLIC.ST URL = 's3://some-bucket-zz/p/' CREDENTIALS = (AWS_KEY_ID ="
            + " 'somekeyid' AWS_SECRET_KEY = '" + STAGE_KEY + "')");
    }

    private static String secretOf(final DatabaseEngine engine) {
        final SecurityObject secret = engine.getCatalog().getDatabase("SEC_DB").getSchema("PUBLIC")
            .getSecurityObjects().get(SecurityObjectKind.SECRET, "S1");
        assertNotNull(secret, "the secret is restored");
        return String.valueOf(secret.getProperties().get("SECRET_STRING"));
    }

    private List<String> filesHolding(final String text) throws IOException {
        final byte[] sought = text.getBytes(StandardCharsets.UTF_8);
        final List<String> holding = new ArrayList<>();
        Files.walkFileTree(dataDir, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(final Path file, final BasicFileAttributes attributes)
                    throws IOException {
                if (holds(Files.readAllBytes(file), sought)) {
                    holding.add(dataDir.relativize(file).toString());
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

    private void assertNothingStored() throws IOException {
        assertEquals(new ArrayList<String>(), filesHolding(PASSWORD));
        assertEquals(new ArrayList<String>(), filesHolding(SECRET));
        assertEquals(new ArrayList<String>(), filesHolding(STAGE_KEY));
    }

    @Test
    public void theLogHoldsNoSecretAndReplaysWithTheKey() throws IOException {
        setSecrets(open(keyFile));
        assertTrue(Files.size(WriteAheadLog.fileOf(dataDir.resolve("wal.log"))) > 0);
        assertNothingStored();
        // The first engine never shut down: the second finds only its log.
        final DatabaseEngine recovered = open(keyFile);
        assertEquals(SECRET, secretOf(recovered));
        assertNotNull(PasswordSignIn.userFor(recovered.getCatalog(), "STORED_U", PASSWORD));
        assertTrue(recovered.execute("SELECT A FROM SEC_DB.PUBLIC.T").isSuccess());
    }

    @Test
    public void theSnapshotHoldsNoSecretAndRestoresWithTheKey() throws IOException {
        final DatabaseEngine first = new DatabaseEngine(config(keyFile));
        setSecrets(first);
        first.shutdown();
        assertNothingStored();
        final DatabaseEngine restored = open(keyFile);
        assertEquals(SECRET, secretOf(restored));
        assertNotNull(PasswordSignIn.userFor(restored.getCatalog(), "STORED_U", PASSWORD));
    }

    @Test
    public void whatWasWrittenUnderAKeyIsNotReadWithoutIt() throws IOException {
        setSecrets(open(keyFile));
        final RuntimeException without = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                open(null);
            }
        });
        assertTrue(messages(without).contains("secrets.keyFile"), messages(without));
        final Path other = work.resolve("other.key");
        Files.write(other, "another key 5527".getBytes(StandardCharsets.UTF_8));
        final RuntimeException wrong = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                open(other);
            }
        });
        assertTrue(messages(wrong).contains("another key"), messages(wrong));
    }

    @Test
    public void aKeyFileThatCannotBeReadStopsTheEngine() {
        final RuntimeException missing = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                open(work.resolve("no-such.key"));
            }
        });
        assertTrue(messages(missing).contains("secrets.keyFile"), messages(missing));
    }

    @Test
    public void withoutAKeyTheStatementIsLoggedAsWritten() throws IOException {
        setSecrets(open(null));
        assertFalse(filesHolding(SECRET).isEmpty(), "no key was asked for");
    }

    private static String messages(final Throwable thrown) {
        final StringBuilder all = new StringBuilder();
        for (Throwable at = thrown; at != null; at = at.getCause()) {
            all.append(at.getMessage()).append('\n');
        }
        return all.toString();
    }
}
