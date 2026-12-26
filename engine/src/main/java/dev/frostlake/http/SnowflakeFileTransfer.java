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
import dev.frostlake.executor.ParseTreeText;
import dev.frostlake.executor.PutSourceCompression;
import dev.frostlake.executor.QueryExecutor;
import dev.frostlake.executor.StagePathSegments;
import dev.frostlake.parser.FrostlakeParser;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * PUT and GET as the Snowflake driver carries them out. The driver moves the files itself, so the statement is
 * answered with the transfer it asks for - the files, the stage's location and the options - and is not run here; the
 * driver builds the statement's result rows itself, as it does against the account.
 *
 * <p>A driver that can reach it is given the server's own object store as the location, the driver's {@code S3} stage
 * type or its {@code GCS} one (see {@link StageClient} and {@link StageObjectHandler}): the files travel through the
 * server, encrypted over the {@code S3} type as the account has them, and enter and leave the stage whole. Any other driver is given the stage's own directory on this machine, the driver's
 * {@code LOCAL_FS} stage type: a PUT's files are written into the directory the engine stages them in, compressed as
 * the driver compresses them, and a GET's are copied out of it. There the server and the client share one file system,
 * and a statement may meet a file that is still being written.
 */
final class SnowflakeFileTransfer {

    /** The size past which the driver splits a file's upload. */
    private static final int THRESHOLD = 200 * 1024 * 1024;
    private static final int DEFAULT_PARALLEL = 4;
    private static final int MASTER_KEY_ID = 1;

    private SnowflakeFileTransfer() {
    }

    /**
     * Whether a statement is a PUT or a GET.
     *
     * @param statement the statement's parse tree
     * @return true for a file transfer
     */
    static boolean isTransfer(final FrostlakeParser.StatementContext statement) {
        return statement.getChildCount() > 0 && (statement.getChild(0) instanceof FrostlakeParser.PutStatementContext
            || statement.getChild(0) instanceof FrostlakeParser.GetStatementContext);
    }

    /**
     * The transfer a PUT or a GET asks of the driver.
     *
     * @param engine    the engine
     * @param session   the session the statement runs in
     * @param statement the statement's parse tree
     * @param queryId   the query ID the transfer runs under
     * @param transfers the server's object store, or null where it has none
     * @param address   where the driver reaches this server, or null where it cannot reach the object store
     * @param client    how the driver reaches the files
     * @return the answer's {@code data}
     * @throws IOException where the stage's directory cannot be made
     */
    static ObjectNode describe(final ConcurrentDatabaseEngine engine, final SessionContext session,
                               final FrostlakeParser.StatementContext statement, final String queryId,
                               final StageTransfers transfers, final String address,
                               final StageClient client) throws IOException {
        final StageTransfers store = address == null || client == StageClient.LOCAL ? null : transfers;
        final ObjectNode data = JsonNodeFactory.instance.objectNode();
        data.put("queryId", queryId);
        data.put("threshold", THRESHOLD);
        // The driver lists the encryption column only when told to, as the account tells it; over a local stage it
        // leaves the column empty, since it writes and reads the files unencrypted.
        data.put("clientShowEncryptionParameter", true);
        if (statement.getChild(0) instanceof FrostlakeParser.PutStatementContext) {
            data.putNull("encryptionMaterial");
            put(engine, session, (FrostlakeParser.PutStatementContext) statement.getChild(0), data,
                client == StageClient.GCS_DOWNLOADS ? null : store, address, client);
        } else {
            // A download's material is a list, one entry a file where the stage encrypts: none over a local stage
            // (live-verified shape). A driver counts the list, so it is never null.
            data.putArray("encryptionMaterial");
            get(engine, session, (FrostlakeParser.GetStatementContext) statement.getChild(0), data, store, address,
                client);
        }
        return data;
    }

    private static void put(final ConcurrentDatabaseEngine engine, final SessionContext session,
                            final FrostlakeParser.PutStatementContext put, final ObjectNode data,
                            final StageTransfers store, final String address, final StageClient client)
            throws IOException {
        boolean autoCompress = true;
        boolean overwrite = false;
        int parallel = DEFAULT_PARALLEL;
        String sourceCompression = "auto_detect";
        for (final FrostlakeParser.StageFileOptionContext option : put.stageFileOption()) {
            final String key = option.optionKey().getText().toUpperCase(Locale.ROOT);
            final String value = valueOf(option.copyOptionValue());
            if ("AUTO_COMPRESS".equals(key)) {
                autoCompress = "TRUE".equalsIgnoreCase(value);
            } else if ("OVERWRITE".equals(key)) {
                overwrite = "TRUE".equalsIgnoreCase(value);
            } else if ("PARALLEL".equals(key)) {
                parallel = Integer.parseInt(value);
            } else if ("SOURCE_COMPRESSION".equals(key)) {
                // The driver refuses a name it does not take in the words it is sent.
                sourceCompression = PutSourceCompression.isTaken(value) ? value.toLowerCase(Locale.ROOT) : value;
            }
        }
        final String[] source = new String[1];
        final boolean[] asSent = new boolean[1];
        final Path directory = engine.inSession(session, new SessionWork<Path>() {
            @Override
            public Path run(final DatabaseEngine bound) throws IOException {
                final QueryExecutor executor = bound.getExecutor();
                source[0] = executor.putSource(put);
                if (store != null) {
                    // The target is looked at now, so that a PUT into a stage that is not there is refused here.
                    executor.putTargetFiles(put, "");
                    asSent[0] = executor.keepsFilesAsSent(put.stageLocation());
                    return null;
                }
                final Path named = Paths.get(source[0]).getFileName();
                return executor.putDirectory(put, named == null ? "" : named.toString());
            }
        });
        data.put("command", "UPLOAD");
        data.putArray("src_locations").add(source[0]);
        data.put("autoCompress", autoCompress);
        data.put("sourceCompression", sourceCompression);
        data.put("parallel", parallel);
        data.put("overwrite", overwrite);
        if (store == null) {
            stageInfo(data, directory);
            return;
        }
        final StageTransfer transfer = store.open(data.path("queryId").asString(), session, put,
            asSent[0] || client != StageClient.S3 ? null : StageCipher.randomKey(), Collections.<String, StageDownload>emptyMap());
        if (transfer.masterKey() != null) {
            material(data.putObject("encryptionMaterial"), transfer);
        }
        objectInfo(data, transfer, address, client);
    }

    private static void get(final ConcurrentDatabaseEngine engine, final SessionContext session,
                            final FrostlakeParser.GetStatementContext get, final ObjectNode data,
                            final StageTransfers store, final String address, final StageClient client)
            throws IOException {
        final String[] target = new String[1];
        final Path[] root = new Path[1];
        final boolean[] asSent = new boolean[1];
        final List<Path> files = engine.inSession(session, new SessionWork<List<Path>>() {
            @Override
            public List<Path> run(final DatabaseEngine bound) {
                final QueryExecutor executor = bound.getExecutor();
                target[0] = executor.getTarget(get);
                root[0] = executor.getRoot(get);
                asSent[0] = store != null && executor.keepsFilesAsSent(get.stageLocation());
                return executor.getFiles(get);
            }
        });
        data.put("command", "DOWNLOAD");
        final ArrayNode sources = data.putArray("src_locations");
        final Map<String, StageDownload> downloads = new LinkedHashMap<String, StageDownload>();
        for (final Path file : files) {
            final String onDisk = StagePathSegments.relativeText(root[0], file);
            final String name = store == null ? onDisk : StagePathSegments.written(onDisk);
            sources.add(name);
            if (store != null) {
                downloads.put(name, new StageDownload(file));
            }
        }
        data.put("localLocation", target[0]);
        data.putArray("presignedUrls");
        int parallel = DEFAULT_PARALLEL;
        for (final FrostlakeParser.StageFileOptionContext option : get.stageFileOption()) {
            if ("PARALLEL".equalsIgnoreCase(option.optionKey().getText())) {
                parallel = Integer.parseInt(valueOf(option.copyOptionValue()));
            }
        }
        data.put("parallel", parallel);
        if (store == null) {
            stageInfo(data, root[0] == null ? Paths.get("") : root[0]);
            return;
        }
        final StageTransfer transfer = store.open(data.path("queryId").asString(), session, null,
            asSent[0] || client != StageClient.S3 ? null : StageCipher.randomKey(), downloads);
        if (transfer.masterKey() != null) {
            final ArrayNode materials = data.putArray("encryptionMaterial");
            for (int i = 0; i < downloads.size(); i++) {
                material(materials.addObject(), transfer);
            }
        }
        if (client == StageClient.GCS_DOWNLOADS) {
            final ArrayNode addresses = data.putArray("presignedUrls");
            for (final String name : downloads.keySet()) {
                addresses.add(address + StageObjectHandler.CONTEXT + StageObjectHandler.BUCKET + "/" + transfer.id()
                    + "/" + URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20").replace("%2F", "/"));
            }
        }
        objectInfo(data, transfer, address, client);
    }

    /** The key a transfer's files are encrypted under. */
    private static void material(final ObjectNode material, final StageTransfer transfer) {
        material.put("queryStageMasterKey", transfer.masterKey());
        material.put("queryId", transfer.queryId());
        material.put("smkId", MASTER_KEY_ID);
    }

    /** What an encrypted object's metadata says of its key, as the driver writes it. */
    static String description(final String queryId) {
        return "{\"queryId\":\"" + queryId + "\",\"smkId\":\"" + MASTER_KEY_ID + "\",\"keySize\":\"128\"}";
    }

    /**
     * The server's object store as the driver's {@code S3} or {@code GCS} stage type takes it. The client signs its
     * requests with the credentials it is given; the server reads no signature, the transfer's identifier admitting the
     * request. Over the {@code GCS} type the files travel as they are.
     */
    private static void objectInfo(final ObjectNode data, final StageTransfer transfer, final String address,
                                   final StageClient client) {
        final ObjectNode stage = data.putObject("stageInfo");
        stage.put("locationType", client == StageClient.S3 ? "S3" : "GCS");
        stage.put("location", StageObjectHandler.BUCKET + "/" + transfer.id() + "/");
        stage.put("path", transfer.id() + "/");
        stage.put("region", "us-east-1");
        stage.put("endPoint", address
            + StageObjectHandler.CONTEXT.substring(0, StageObjectHandler.CONTEXT.length() - 1));
        final ObjectNode credentials = stage.putObject("creds");
        if (client == StageClient.S3) {
            credentials.put("AWS_KEY_ID", "frostlake");
            credentials.put("AWS_SECRET_KEY", transfer.id());
            credentials.put("AWS_TOKEN", transfer.id());
        } else {
            credentials.put("GCS_ACCESS_TOKEN", transfer.id());
        }
        stage.put("isClientSideEncrypted", transfer.masterKey() != null);
    }

    /** The stage's location as the driver's {@code LOCAL_FS} stage type takes it. */
    private static void stageInfo(final ObjectNode data, final Path directory) {
        final ObjectNode stage = data.putObject("stageInfo");
        stage.put("locationType", "LOCAL_FS");
        stage.put("location", directory.toAbsolutePath().toString());
        stage.put("path", "");
        stage.putNull("region");
        stage.putObject("creds");
        stage.put("isClientSideEncrypted", false);
    }

    /** An option's value: a quoted text's content, any other value as written. */
    private static String valueOf(final FrostlakeParser.CopyOptionValueContext value) {
        return value.STRING_LITERAL() != null ? ParseTreeText.extractStringLiteral(value.STRING_LITERAL())
            : value.getText();
    }
}
