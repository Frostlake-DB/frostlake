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
package dev.frostlake.http;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.SessionWork;
import dev.frostlake.parser.FrostlakeParser;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.SequenceInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * The file transfers a server carries between Snowflake's driver and its stages. A file received is kept aside until
 * it is whole, and goes into its stage holding the engine, as the engine's own PUT writes it; a file sent is a copy
 * taken holding the engine. So no statement sees half a file, and none is changed while it is sent.
 */
final class StageTransfers {

    /** How long after its last request a transfer is forgotten. */
    private static final long KEPT_NANOS = TimeUnit.HOURS.toNanos(1);
    private static final int KEPT_DIGESTS = 10_000;

    private final ConcurrentDatabaseEngine engine;
    private final Map<String, StageTransfer> transfers = new ConcurrentHashMap<String, StageTransfer>();
    /** The digests files were uploaded with, by path, each with the file's size and time of change. */
    private final Map<String, String[]> digests = Collections.synchronizedMap(
        new LinkedHashMap<String, String[]>() {
            @Override
            protected boolean removeEldestEntry(final Map.Entry<String, String[]> eldest) {
                return size() > KEPT_DIGESTS;
            }
        });
    private Path aside;

    /** @param engine the engine whose stages the files are moved to and from */
    StageTransfers(final ConcurrentDatabaseEngine engine) {
        this.engine = engine;
    }

    /**
     * Opens a transfer.
     *
     * @param queryId   the query ID the statement runs under
     * @param session   the session the statement runs in
     * @param put       the PUT, or null for a GET
     * @param masterKey the transfer's master key, or null
     * @param downloads the files a GET downloads, by name
     * @return the transfer
     */
    StageTransfer open(final String queryId, final SessionContext session,
                       final FrostlakeParser.PutStatementContext put, final String masterKey,
                       final Map<String, StageDownload> downloads) {
        final long now = System.nanoTime();
        for (final StageTransfer kept : transfers.values()) {
            if (now - kept.usedAt() > KEPT_NANOS) {
                forget(kept);
            }
        }
        final StageTransfer opened = new StageTransfer(UUID.randomUUID().toString(), queryId, session, put,
            masterKey, downloads);
        transfers.put(opened.id(), opened);
        return opened;
    }

    /** The transfer of an identifier, or null. */
    StageTransfer find(final String id) {
        final StageTransfer found = transfers.get(id);
        if (found != null) {
            found.used();
        }
        return found;
    }

    private void forget(final StageTransfer ended) {
        transfers.remove(ended.id());
        for (final StageUpload upload : ended.uploads().values()) {
            discard(upload);
        }
    }

    /** Drops the parts of an upload that ends without its file. */
    void discard(final StageUpload upload) {
        for (final Path part : upload.parts().values()) {
            drop(part);
        }
    }

    private static void drop(final Path file) {
        if (file != null) {
            file.toFile().delete();
        }
    }

    /**
     * Keeps a body aside.
     *
     * @param body     the content
     * @param declared how many bytes it is to have, or -1 where the request does not say
     * @return the file holding it
     * @throws IOException where the body ends early or cannot be read
     */
    Path receive(final InputStream body, final long declared) throws IOException {
        final Path received = newFile();
        boolean whole = false;
        try {
            final long bytes = Files.copy(body, received, StandardCopyOption.REPLACE_EXISTING);
            if (declared >= 0 && bytes != declared) {
                throw new IOException("The body holds " + bytes + " bytes where " + declared + " were declared");
            }
            whole = true;
            return received;
        } finally {
            if (!whole) {
                drop(received);
            }
        }
    }

    /**
     * Puts a received file into the PUT's stage, whole: decrypted aside first, then moved to its place holding the
     * engine.
     *
     * @param transfer the PUT's transfer
     * @param name     the file's name under the PUT's target
     * @param parts    the received content, in order; gone afterwards
     * @param metadata the object's metadata
     * @throws IOException where the content cannot be decrypted or written
     */
    void store(final StageTransfer transfer, final String name, final List<Path> parts,
               final Map<String, String> metadata) throws IOException {
        final Path plain = newFile();
        try {
            final List<InputStream> opened = new ArrayList<InputStream>();
            try {
                for (final Path part : parts) {
                    opened.add(Files.newInputStream(part));
                }
                try (InputStream received = new SequenceInputStream(Collections.enumeration(opened));
                     OutputStream out = Files.newOutputStream(plain)) {
                    if (transfer.masterKey() != null && metadata.get(StageObjectHandler.KEY) != null) {
                        StageCipher.decrypt(received, out, metadata.get(StageObjectHandler.KEY),
                            metadata.get(StageObjectHandler.IV), transfer.masterKey());
                    } else {
                        received.transferTo(out);
                    }
                }
            } finally {
                for (final InputStream in : opened) {
                    in.close();
                }
            }
            engine.inSession(transfer.session(), new SessionWork<Void>() {
                @Override
                public Void run(final DatabaseEngine bound) throws IOException {
                    final Path file = bound.getExecutor().putFile(transfer.put(), name);
                    Files.move(plain, file, StandardCopyOption.REPLACE_EXISTING);
                    final String digest = metadata.get(StageObjectHandler.DIGEST);
                    if (digest != null) {
                        digests.put(file.toString(), new String[] {digest, stamp(file)});
                    }
                    return null;
                }
            });
        } finally {
            drop(plain);
            for (final Path part : parts) {
                drop(part);
            }
        }
    }

    /** The files already at a PUT's target whose names begin so: their sizes by their names. */
    Map<String, Long> existing(final StageTransfer transfer, final String prefix) throws IOException {
        return engine.inSession(transfer.session(), new SessionWork<Map<String, Long>>() {
            @Override
            public Map<String, Long> run(final DatabaseEngine bound) throws IOException {
                return bound.getExecutor().putTargetFiles(transfer.put(), prefix);
            }
        });
    }

    /**
     * A file a GET downloads, as it is now.
     *
     * @param transfer the GET's transfer
     * @param download the file
     * @param copied   whether its content is asked for: a copy, which the caller deletes
     * @return the file, or null where the stage no longer holds it
     * @throws IOException where it cannot be read
     */
    StagedContent content(final StageTransfer transfer, final StageDownload download, final boolean copied)
            throws IOException {
        return engine.inSession(transfer.session(), new SessionWork<StagedContent>() {
            @Override
            public StagedContent run(final DatabaseEngine bound) throws IOException {
                final Path staged = download.staged();
                if (!Files.isRegularFile(staged)) {
                    return null;
                }
                final String[] kept = digests.get(staged.toString());
                final String digest = kept != null && kept[1].equals(stamp(staged)) ? kept[0] : null;
                if (!copied) {
                    return new StagedContent(staged, Files.size(staged), digest);
                }
                final Path copy = newFile();
                boolean whole = false;
                try {
                    Files.copy(staged, copy, StandardCopyOption.REPLACE_EXISTING);
                    whole = true;
                    return new StagedContent(copy, Files.size(copy), digest);
                } finally {
                    if (!whole) {
                        drop(copy);
                    }
                }
            }
        });
    }

    /** What tells whether a file is still the one that was written: its size and its time of change. */
    private static String stamp(final Path file) throws IOException {
        return Files.size(file) + "@" + Files.getLastModifiedTime(file).toMillis();
    }

    private Path newFile() throws IOException {
        // Not a temporary file, whose mode would close a staged file to everyone but the server.
        return asideDirectory().resolve(UUID.randomUUID().toString());
    }

    /** Where the files under way are kept, or null before the first. */
    synchronized Path directory() {
        return aside;
    }

    private synchronized Path asideDirectory() throws IOException {
        if (aside == null) {
            aside = Files.createTempDirectory("frostlake-transfers");
        }
        return aside;
    }

    /** Ends every transfer, as the server stops. */
    synchronized void close() {
        transfers.clear();
        if (aside != null) {
            final File[] left = aside.toFile().listFiles();
            if (left != null) {
                for (final File file : left) {
                    file.delete();
                }
            }
            drop(aside);
            aside = null;
        }
    }
}
