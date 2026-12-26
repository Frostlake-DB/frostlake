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

package dev.frostlake.persistence;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.transaction.AppendedRecord;
import dev.frostlake.transaction.Transaction;
import dev.frostlake.transaction.TransactionManager;
import dev.frostlake.transaction.TransactionOutcome;
import dev.frostlake.transaction.WalSink;
import dev.frostlake.transaction.WalStatementContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * A failure on a durability path is reported as itself: a second failure while cleaning up after it (reopening the
 * log, rolling back, noting the record as not applied) rides along as a suppressed exception instead of replacing it.
 */
public class WalFailureKeepsCauseTest {

    @TempDir
    Path dir;

    private DatabaseEngine engine;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    @Test
    public void aCompactionFailureSurvivesAFailedReopen() throws IOException {
        final WriteAheadLog log = new WriteAheadLog(dir.resolve("wal.log"));
        final Path path = WriteAheadLog.fileOf(dir.resolve("wal.log"));
        try {
            log.appendTransaction(Collections.singletonList("INSERT INTO t VALUES (1)"));
            log.appendCheckpoint("c1");
            // The compacted log has nowhere to go, and the log itself can no longer be opened for writing.
            Files.createDirectory(path.resolveSibling("log.compact"));
            assumeFalse(!path.toFile().setWritable(false) || Files.isWritable(path), "file permissions are enforced");
            final IOException failed = assertThrows(IOException.class, new Executable() {
                @Override
                public void execute() throws IOException {
                    log.truncateToCheckpoint("c1");
                }
            });
            assertTrue(failed.getMessage().contains("log.compact"), failed.getMessage());
            assertEquals(1, failed.getSuppressed().length);
            assertTrue(failed.getSuppressed()[0].getMessage().contains("wal.log"),
                failed.getSuppressed()[0].getMessage());
        } finally {
            path.toFile().setWritable(true);
            log.close();
        }
    }

    @Test
    public void aCommitTheLogRefusedSurvivesAFailedRollback() {
        final TransactionManager manager = engine.getTransactionManager();
        final RuntimeException refused = new RuntimeException("the log refused the commit");
        final RuntimeException notRolledBack = new RuntimeException("the rollback failed");
        manager.setWalSink(new WalSink() {
            @Override
            public AppendedRecord appendTransaction(final List<String> statements, final List<Instant> instants,
                                                    final List<WalStatementContext> contexts) {
                throw refused;
            }
        });
        final Transaction txn = manager.beginTransaction();
        txn.logStatementForWal("INSERT INTO t VALUES (1)", Instant.now(), null);
        txn.onOutcome(new TransactionOutcome() {
            @Override
            public void committed() {
            }

            @Override
            public void rolledBack() {
                throw notRolledBack;
            }
        });
        final RuntimeException thrown = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                manager.commit();
            }
        });
        assertSame(refused, thrown);
        assertEquals(1, thrown.getSuppressed().length);
        assertSame(notRolledBack, thrown.getSuppressed()[0]);
        assertFalse(manager.hasActiveTransaction(), "the failed commit ends the transaction");
    }

    @Test
    public void aCommitWhoseRecordStandsSaysSo() {
        final TransactionManager manager = engine.getTransactionManager();
        final RuntimeException notApplied = new RuntimeException("the apply failed");
        final RuntimeException stands = new RuntimeException("the record stands");
        manager.setWalSink(new WalSink() {
            @Override
            public AppendedRecord appendTransaction(final List<String> statements, final List<Instant> instants,
                                                    final List<WalStatementContext> contexts) {
                return new AppendedRecord() {
                    @Override
                    public void takeBack() {
                        throw stands;
                    }
                };
            }
        });
        final Transaction txn = manager.beginTransaction();
        txn.logStatementForWal("INSERT INTO t VALUES (1)", Instant.now(), null);
        txn.onOutcome(new TransactionOutcome() {
            @Override
            public void committed() {
                throw notApplied;
            }

            @Override
            public void rolledBack() {
            }
        });
        final RuntimeException thrown = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                manager.commit();
            }
        });
        assertEquals("Failed to commit transaction: the record stands", thrown.getMessage());
        assertSame(notApplied, thrown.getCause());
        assertEquals(1, thrown.getSuppressed().length);
        assertSame(stands, thrown.getSuppressed()[0]);
        assertFalse(manager.hasActiveTransaction(), "the failed commit ends the transaction");
    }
}
