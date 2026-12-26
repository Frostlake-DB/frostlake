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

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The object store Snowflake's driver moves a PUT's and a GET's files through: the part of Amazon S3's interface the
 * driver's client speaks - a bucket's objects listed by prefix, and an object's metadata, bytes and upload, whole or in
 * parts - and what it speaks of Google Cloud Storage's, which differs in the names of the headers, over the transfers a statement's answer opened (see {@link StageTransfers}). An object's key is the
 * transfer's identifier and the file's name; the identifier, which only that answer gives away, is what admits a
 * request. A file that cannot be stored is refused with 400 or 404, which the driver reports at once, where it repeats
 * a request refused any other way.
 */
final class StageObjectHandler implements HttpHandler {

    /** Where the object store is reached. */
    static final String CONTEXT = "/stage-objects/";
    /** The one bucket. No host name may hold its capitals, so a client writes it into the path. */
    static final String BUCKET = "FROSTLAKE_STAGES";
    /** The metadata the driver keeps a file's wrapped key, initialization vector, key description and digest under. */
    static final String KEY = "x-amz-key";
    static final String IV = "x-amz-iv";
    static final String DESCRIPTION = "x-amz-matdesc";
    static final String DIGEST = "sfc-digest";

    private static final Logger logger = LoggerFactory.getLogger(StageObjectHandler.class);
    private static final String METADATA = "x-amz-meta-";
    /** The prefix of an object's metadata in Google's interface. */
    private static final String GOOGLE_METADATA = "x-goog-meta-";
    /** The version Google's interface writes an object over, {@code 0} for none: the object is not to be there yet. */
    private static final String GOOGLE_VERSION = "x-goog-if-generation-match";
    private static final String XML = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n";

    /** One range of an object's bytes, its last byte left out for the rest of the object. */
    private static final Pattern RANGE = Pattern.compile("bytes=(\\d{1,18})-(\\d{0,18})");

    private final StageTransfers transfers;

    /** @param transfers the server's transfers */
    StageObjectHandler(final StageTransfers transfers) {
        this.transfers = transfers;
    }

    @Override
    public void handle(final HttpExchange exchange) throws IOException {
        try {
            final String path = exchange.getRequestURI().getRawPath();
            final String below = path.length() > CONTEXT.length() ? path.substring(CONTEXT.length()) : "";
            final int slash = below.indexOf('/');
            final String bucket = slash < 0 ? below : below.substring(0, slash);
            final Map<String, String> query = parameters(exchange.getRequestURI().getRawQuery());
            if (query.containsKey("accelerate") && BUCKET.equals(bucket)) {
                // A client that asks whether the bucket is reached at an accelerated address learns it is not.
                send(exchange, 200, XML + "<AccelerateConfiguration xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"/>");
                return;
            }
            final String key = slash < 0 || slash == below.length() - 1 ? null : decodedPath(below.substring(slash + 1));
            final String named = key != null ? key : query.containsKey("prefix") ? query.get("prefix") : "";
            final int inner = named.indexOf('/');
            final StageTransfer transfer = !BUCKET.equals(bucket) || inner < 0 ? null
                : transfers.find(named.substring(0, inner));
            if (transfer == null) {
                refuse(exchange, 404, "NoSuchBucket", "The specified bucket does not exist");
                return;
            }
            final String name = named.substring(inner + 1);
            if (key == null) {
                list(exchange, transfer, name, query);
            } else if (transfer.put() != null) {
                upload(exchange, transfer, name, query);
            } else {
                download(exchange, transfer, name);
            }
        } catch (final IOException | RuntimeException failed) {
            if (exchange.getResponseCode() != -1) {
                throw failed;
            }
            logger.debug("A stage file's transfer failed", failed);
            refuse(exchange, 400, "InvalidRequest", String.valueOf(failed.getMessage()));
        } finally {
            exchange.close();
        }
    }

    private void list(final HttpExchange exchange, final StageTransfer transfer, final String prefix,
                      final Map<String, String> query) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) {
            refuse(exchange, 405, "MethodNotAllowed", "The specified method is not allowed against this resource.");
            return;
        }
        final boolean encoded = "url".equals(query.get("encoding-type"));
        final StringBuilder answer = new StringBuilder(XML).append("<ListBucketResult><Name>").append(BUCKET)
            .append("</Name><Prefix>").append(text(transfer.id() + "/" + prefix, encoded))
            .append("</Prefix><MaxKeys>1000</MaxKeys><IsTruncated>false</IsTruncated>");
        if (encoded) {
            answer.append("<EncodingType>url</EncodingType>");
        }
        if (transfer.put() != null) {
            for (final Map.Entry<String, Long> file : transfers.existing(transfer, prefix).entrySet()) {
                entry(answer, transfer, file.getKey(), file.getValue().longValue(), "stored", encoded);
            }
        } else {
            for (final Map.Entry<String, StageDownload> file : transfer.downloads().entrySet()) {
                final Path staged = file.getValue().staged();
                if (file.getKey().startsWith(prefix) && Files.isRegularFile(staged)) {
                    entry(answer, transfer, file.getKey(), Files.size(staged), tag(transfer, file.getValue(), staged),
                        encoded);
                }
            }
        }
        send(exchange, 200, answer.append("</ListBucketResult>").toString());
    }

    private static void entry(final StringBuilder answer, final StageTransfer transfer, final String name,
                              final long size, final String tag, final boolean encoded) {
        answer.append("<Contents><Key>").append(text(transfer.id() + "/" + name, encoded)).append("</Key><LastModified>")
            .append(Instant.now().truncatedTo(ChronoUnit.SECONDS)).append("</LastModified><ETag>&quot;").append(tag)
            .append("&quot;</ETag><Size>").append(transfer.masterKey() == null ? size
                : StageCipher.encryptedSize(size)).append("</Size><StorageClass>STANDARD</StorageClass></Contents>");
    }

    /**
     * A downloaded object's tag: the MD5 of the bytes it travels as, hexadecimal, the file's own where it travels as it
     * is and its encrypted form's otherwise, which is what a client that checks a download compares it with.
     */
    private static String tag(final StageTransfer transfer, final StageDownload download, final Path file)
            throws IOException {
        try (InputStream plain = Files.newInputStream(file);
             InputStream in = transfer.masterKey() == null ? plain
                 : StageCipher.encrypting(plain, download.fileKey(), download.iv())) {
            final MessageDigest md5 = MessageDigest.getInstance("MD5");
            final byte[] buffer = new byte[1 << 16];
            for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) {
                md5.update(buffer, 0, read);
            }
            return String.format(Locale.ROOT, "%032x", new BigInteger(1, md5.digest()));
        } catch (final NoSuchAlgorithmException missing) {
            throw new IOException(missing);
        }
    }

    private void download(final HttpExchange exchange, final StageTransfer transfer, final String name)
            throws IOException {
        final boolean head = "HEAD".equals(exchange.getRequestMethod());
        if (!head && !"GET".equals(exchange.getRequestMethod())) {
            refuse(exchange, 405, "MethodNotAllowed", "The specified method is not allowed against this resource.");
            return;
        }
        final StageDownload download = transfer.downloads().get(name);
        if (download == null) {
            refuse(exchange, 404, "NoSuchKey", "The specified key does not exist.");
            return;
        }
        final StagedContent content = transfers.content(transfer, download, !head);
        if (content == null) {
            refuse(exchange, 404, "NoSuchKey", "The specified key does not exist.");
            return;
        }
        if (head) {
            final long size = describe(exchange.getResponseHeaders(), transfer, download, content);
            exchange.getResponseHeaders().set("Content-Length", String.valueOf(size));
            exchange.sendResponseHeaders(200, -1);
            return;
        }
        try {
            final long size = describe(exchange.getResponseHeaders(), transfer, download, content);
            final long[] range = range(exchange.getRequestHeaders().getFirst("Range"), size);
            final long length = range == null ? size : range[1] - range[0] + 1;
            if (range != null) {
                exchange.getResponseHeaders().set("Content-Range", "bytes " + range[0] + "-" + range[1] + "/" + size);
            }
            exchange.sendResponseHeaders(range == null ? 200 : 206, length == 0 ? -1 : length);
            if (length > 0) {
                try (InputStream plain = Files.newInputStream(content.file());
                     InputStream sent = transfer.masterKey() == null ? plain
                         : StageCipher.encrypting(plain, download.fileKey(), download.iv());
                     OutputStream out = exchange.getResponseBody()) {
                    if (range == null) {
                        sent.transferTo(out);
                    } else {
                        sent.skipNBytes(range[0]);
                        copy(sent, out, length);
                    }
                }
            }
        } finally {
            Files.deleteIfExists(content.file());
        }
    }

    /**
     * The part of an object a request asks for, its first and last byte; null for the whole of it, as for a request
     * whose range is none this store reads or lies past the object's end.
     */
    private static long[] range(final String written, final long size) {
        final Matcher range = RANGE.matcher(written == null ? "" : written.trim());
        if (!range.matches()) {
            return null;
        }
        final long first = Long.parseLong(range.group(1));
        final long last = range.group(2).isEmpty() ? size - 1 : Math.min(Long.parseLong(range.group(2)), size - 1);
        return first > last ? null : new long[] {first, last};
    }

    private static void copy(final InputStream from, final OutputStream to, final long length) throws IOException {
        final byte[] buffer = new byte[1 << 16];
        long left = length;
        while (left > 0) {
            final int read = from.read(buffer, 0, (int) Math.min(buffer.length, left));
            if (read < 0) {
                throw new IOException("The file ended " + left + " bytes early");
            }
            to.write(buffer, 0, read);
            left -= read;
        }
    }

    /** Writes a file's headers but its length, which is answered. */
    private static long describe(final Headers headers, final StageTransfer transfer, final StageDownload download,
                                 final StagedContent content) throws IOException {
        final boolean encrypted = transfer.masterKey() != null;
        headers.set("Content-Type", "application/octet-stream");
        headers.set("ETag", "\"" + tag(transfer, download, content.file()) + "\"");
        if (content.digest() != null) {
            headers.set(METADATA + DIGEST, content.digest());
            headers.set(GOOGLE_METADATA + DIGEST, content.digest());
        }
        if (encrypted) {
            headers.set(METADATA + KEY, StageCipher.wrap(download.fileKey(), transfer.masterKey()));
            headers.set(METADATA + IV, download.iv());
            headers.set(METADATA + DESCRIPTION, SnowflakeFileTransfer.description(transfer.queryId()));
        }
        return encrypted ? StageCipher.encryptedSize(content.size()) : content.size();
    }

    private void upload(final HttpExchange exchange, final StageTransfer transfer, final String name,
                        final Map<String, String> query) throws IOException {
        final String method = exchange.getRequestMethod();
        final String id = query.get("uploadId");
        final StageUpload upload = id == null ? null : transfer.uploads().get(id);
        if (id != null && (upload == null || !upload.name().equals(name))) {
            refuse(exchange, 404, "NoSuchUpload", "The specified multipart upload does not exist.");
        } else if ("HEAD".equals(method) && upload == null) {
            // A client asks whether the file is at the target already, before it sends it.
            final Long size = transfers.existing(transfer, name).get(name);
            if (size == null) {
                refuse(exchange, 404, "NoSuchKey", "The specified key does not exist.");
            } else {
                exchange.getResponseHeaders().set("Content-Length", String.valueOf(transfer.masterKey() == null
                    ? size.longValue() : StageCipher.encryptedSize(size.longValue())));
                exchange.sendResponseHeaders(200, -1);
            }
        } else if ("PUT".equals(method) && upload != null) {
            final Path replaced = upload.keep(Integer.parseInt(query.get("partNumber")), received(exchange));
            if (replaced != null) {
                Files.deleteIfExists(replaced);
            }
            exchange.getResponseHeaders().set("ETag", "\"" + UUID.randomUUID() + "\"");
            exchange.sendResponseHeaders(200, -1);
        } else if ("PUT".equals(method) && "0".equals(exchange.getRequestHeaders().getFirst(GOOGLE_VERSION))
                && transfers.existing(transfer, name).containsKey(name)) {
            exchange.getRequestBody().transferTo(OutputStream.nullOutputStream());
            refuse(exchange, 412, "PreconditionFailed", "At least one of the pre-conditions you specified did not hold.");
        } else if ("PUT".equals(method)) {
            final Map<String, String> metadata = metadata(exchange.getRequestHeaders());
            transfers.store(transfer, name, Collections.singletonList(received(exchange)), metadata);
            exchange.getResponseHeaders().set("ETag", "\"" + UUID.randomUUID() + "\"");
            exchange.sendResponseHeaders(200, -1);
        } else if ("POST".equals(method) && query.containsKey("uploads")) {
            final String begun = UUID.randomUUID().toString();
            transfer.uploads().put(begun, new StageUpload(name, metadata(exchange.getRequestHeaders())));
            send(exchange, 200, XML + "<InitiateMultipartUploadResult><Bucket>" + BUCKET + "</Bucket><Key>"
                + text(transfer.id() + "/" + name, false) + "</Key><UploadId>" + begun
                + "</UploadId></InitiateMultipartUploadResult>");
        } else if ("POST".equals(method) && upload != null) {
            exchange.getRequestBody().readAllBytes();
            final List<Path> parts = new ArrayList<Path>(upload.parts().values());
            transfer.uploads().remove(id);
            transfers.store(transfer, name, parts, upload.metadata());
            send(exchange, 200, XML + "<CompleteMultipartUploadResult><Bucket>" + BUCKET + "</Bucket><Key>"
                + text(transfer.id() + "/" + name, false) + "</Key><ETag>&quot;" + begunTag(id)
                + "&quot;</ETag></CompleteMultipartUploadResult>");
        } else if ("DELETE".equals(method) && upload != null) {
            transfer.uploads().remove(id);
            transfers.discard(upload);
            exchange.sendResponseHeaders(204, -1);
        } else {
            refuse(exchange, 405, "MethodNotAllowed", "The specified method is not allowed against this resource.");
        }
    }

    private static String begunTag(final String uploadId) {
        return uploadId + "-parts";
    }

    /** The request's body kept aside: the content of its chunks where it is sent in them. */
    private Path received(final HttpExchange exchange) throws IOException {
        final Headers headers = exchange.getRequestHeaders();
        final String encoding = headers.getFirst("Content-Encoding");
        final String hash = headers.getFirst("x-amz-content-sha256");
        final boolean chunked = encoding != null && encoding.contains("aws-chunked")
            || hash != null && hash.startsWith("STREAMING-");
        final String declared = headers.getFirst(chunked ? "x-amz-decoded-content-length" : "Content-Length");
        final InputStream body = chunked ? new AwsChunkedStream(exchange.getRequestBody()) : exchange.getRequestBody();
        return transfers.receive(body, declared == null ? -1L : Long.parseLong(declared.trim()));
    }

    private static Map<String, String> metadata(final Headers headers) {
        final Map<String, String> metadata = new LinkedHashMap<String, String>();
        for (final Map.Entry<String, List<String>> header : headers.entrySet()) {
            final String name = header.getKey() == null ? "" : header.getKey().toLowerCase(Locale.ROOT);
            if (name.startsWith(METADATA) && !header.getValue().isEmpty()) {
                metadata.put(name.substring(METADATA.length()), header.getValue().get(0));
            } else if (name.startsWith(GOOGLE_METADATA) && !header.getValue().isEmpty()) {
                metadata.put(name.substring(GOOGLE_METADATA.length()), header.getValue().get(0));
            }
        }
        return metadata;
    }

    private static Map<String, String> parameters(final String raw) {
        final Map<String, String> parameters = new LinkedHashMap<String, String>();
        if (raw != null) {
            for (final String pair : raw.split("&")) {
                final int equals = pair.indexOf('=');
                parameters.put(URLDecoder.decode(equals < 0 ? pair : pair.substring(0, equals), StandardCharsets.UTF_8),
                    equals < 0 ? "" : URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8));
            }
        }
        return parameters;
    }

    /** A path decoded: a plus sign in one is itself. */
    private static String decodedPath(final String raw) {
        return URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    /** A name as an answer's text holds it. */
    private static String text(final String name, final boolean encoded) {
        return encoded ? URLEncoder.encode(name, StandardCharsets.UTF_8)
            : name.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static void refuse(final HttpExchange exchange, final int status, final String code, final String message)
            throws IOException {
        if ("HEAD".equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        send(exchange, status, XML + "<Error><Code>" + code + "</Code><Message>" + text(message, false)
            + "</Message></Error>");
    }

    private static void send(final HttpExchange exchange, final int status, final String xml) throws IOException {
        final byte[] bytes = xml.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/xml");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
