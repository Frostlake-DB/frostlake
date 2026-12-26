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

package dev.frostlake.http.streaming;

import io.airlift.compress.zstd.ZstdInputStream;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The files a streaming SDK sends a batch in when it has more buffered than it sends as rows. The API's
 * documentation describes none of this; it is what version 1.9.0 of the Java SDK does. As its client starts it asks
 * the pipe for a place to put files and a key ({@code :pipe-info}). A large batch it then compresses with zstd,
 * encrypts with AES-256 in counter mode under that key and an initial counter of its own choosing, writes to the
 * place with an S3 {@code PutObject}, and names to the channel's {@code /filebuffer} endpoint in place of the rows,
 * with the counter it chose.
 *
 * <p>The place handed out is this server: a bucket that is one of its own paths, under a prefix made for the asking
 * client, which is what lets a file in - an object written under no prefix this server handed out is refused. A
 * file is kept in memory until a channel has loaded it, and for a quarter of an hour at most. The files held
 * together take no more than a quarter of the heap: a file that would carry them past it is answered as an object
 * store answers a client it asks to slow down.
 */
public final class StreamingFiles {

    /** The bucket the files are written to: a path of this server, as an S3 client addresses a bucket by path. */
    public static final String BUCKET = "frostlake-streaming-files";
    /** The context path the bucket is served at. */
    public static final String CONTEXT = "/" + BUCKET;

    /** When the place a pipe's information names ends: the first day of 2100, in milliseconds. */
    private static final long NO_EXPIRY_MS = 4102444800000L;
    /** How long a file nobody loaded is kept, in milliseconds. */
    private static final long KEPT_MS = 15L * 60L * 1000L;
    /** The least a store holds, however small the heap: two files of the size the SDK writes. */
    private static final long MIN_HELD_BYTES = 64L * 1024L * 1024L;
    private static final byte[] ZSTD_MAGIC = {(byte) 0x28, (byte) 0xB5, (byte) 0x2F, (byte) 0xFD};

    private final byte[] key = new byte[32];
    private final String keyId = UUID.randomUUID().toString().substring(0, 8);
    private final Set<String> prefixes = ConcurrentHashMap.newKeySet();
    private final Map<String, byte[]> files = new ConcurrentHashMap<>();
    private final Map<String, Long> storedAt = new ConcurrentHashMap<>();
    /** The most bytes the files held may take together. */
    private final long maxHeldBytes;
    /** The bytes the files held take together. Guarded, with every change of the files, by this store's monitor. */
    private long heldBytes;

    /** A store with a key of its own, made anew with every server, that holds up to a quarter of the heap. */
    public StreamingFiles() {
        this(Math.max(MIN_HELD_BYTES, Runtime.getRuntime().maxMemory() / 4L));
    }

    /**
     * A store that holds so many bytes of files at most.
     *
     * @param maxHeldBytes the most bytes the files held may take together
     */
    StreamingFiles(final long maxHeldBytes) {
        this.maxHeldBytes = maxHeldBytes;
        new SecureRandom().nextBytes(key);
    }

    /** The bytes the files held take together. */
    synchronized long heldBytes() {
        return heldBytes;
    }

    /**
     * What a pipe tells a streaming SDK as its client starts: where to write files, the key to encrypt them with,
     * and the encoding a BINARY column's text is read in.
     *
     * @param host        the host and port the client reached this server at
     * @param binaryInput the encoding of a BINARY column's text
     * @return the answer
     */
    public ObjectNode pipeInfo(final String host, final String binaryInput) {
        final String prefix = BUCKET + "/" + UUID.randomUUID() + "/";
        prefixes.add(prefix);
        final ObjectNode answer = JsonNodeFactory.instance.objectNode();
        answer.set("rowset_stage_location", location(host, prefix));
        answer.set("durable_stage_location", location(host, prefix));
        final ObjectNode encryption = answer.putObject("encryption_info");
        encryption.put("pipe_key", Base64.getEncoder().encodeToString(key));
        encryption.put("pipe_key_id", keyId);
        encryption.put("diversifier", "frostlake");
        answer.putObject("parameter_overrides").put("binary_input_format", binaryInput);
        return answer;
    }

    /** A place in the shape the SDK reads one: an S3 location whose endpoint is this server. */
    private static ObjectNode location(final String host, final String prefix) {
        final ObjectNode location = JsonNodeFactory.instance.objectNode();
        location.put("expiry_time_ms", NO_EXPIRY_MS);
        location.put("location_type", "S3");
        location.put("use_s3_regional_url", false);
        location.put("location", prefix);
        location.put("region", "us-east-1");
        location.put("storage_endpoint", host);
        // The upload is signed with these and the signature is not judged: the prefix is what lets a file in.
        final ObjectNode credentials = location.putObject("creds");
        credentials.put("AWS_KEY_ID", "frostlake");
        credentials.put("AWS_SECRET_KEY", "frostlake");
        credentials.put("AWS_TOKEN", "frostlake");
        return location;
    }

    /**
     * Keeps a file a client wrote.
     *
     * @param path    the object's path: the bucket, the client's prefix and the file's name
     * @param content the file
     * @return the file's entity tag, as an object store answers a write
     * @throws StreamingRefusal where the path is under no prefix this server handed out, or the files held leave
     *                          no room for this one
     */
    public synchronized String store(final String path, final byte[] content) {
        final int nameAt = path.lastIndexOf('/') + 1;
        if (!prefixes.contains(path.substring(0, nameAt)) || nameAt == path.length()) {
            throw new StreamingRefusal(403, "AccessDenied", "Access Denied");
        }
        final long now = System.currentTimeMillis();
        final Iterator<Map.Entry<String, Long>> each = storedAt.entrySet().iterator();
        while (each.hasNext()) {
            final Map.Entry<String, Long> one = each.next();
            if (one.getValue().longValue() + KEPT_MS < now) {
                final byte[] expired = files.remove(one.getKey());
                heldBytes -= expired == null ? 0L : expired.length;
                each.remove();
            }
        }
        final byte[] replaced = files.get(path);
        final long freed = replaced == null ? 0L : replaced.length;
        if (heldBytes - freed + content.length > maxHeldBytes) {
            // What an object store answers a client that writes faster than it takes.
            throw new StreamingRefusal(503, "SlowDown", "Please reduce your request rate.");
        }
        files.put(path, content);
        heldBytes += content.length - freed;
        storedAt.put(path, Long.valueOf(now));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(content));
        } catch (final GeneralSecurityException unavailable) {
            throw new IllegalStateException("MD5 is not available", unavailable);
        }
    }

    /**
     * The rows of one piece of a file, as a channel's {@code /filebuffer} request names it: the bytes from {@code
     * fragment_start_byte_offset} on, {@code fragment_length_bytes} of them, decrypted under the key {@code
     * master_key_id} names with the initial counter {@code iv_base64}, and read as zstd where they are.
     *
     * @param fragment the piece as the request names it
     * @return its rows, one JSON object a line
     * @throws StreamingRefusal where the file is not held, or the piece cannot be read
     */
    public byte[] rows(final JsonNode fragment) {
        final String path = fragment.path("file_path").asString("");
        final byte[] file = files.get(path);
        if (file == null) {
            throw StreamingRefusal.badRequest("The file '" + path + "' was not written to this server.");
        }
        final long start = fragment.path("fragment_start_byte_offset").asLong(0L);
        final long length = fragment.path("fragment_length_bytes").asLong(file.length - start);
        if (start < 0 || length < 0 || start + length > file.length) {
            throw StreamingRefusal.badRequest("The file '" + path + "' holds no bytes " + start + " to "
                + (start + length) + ".");
        }
        if (!keyId.equals(fragment.path("master_key_id").asString(""))) {
            throw StreamingRefusal.badRequest("The file '" + path + "' is encrypted under a key this server did"
                + " not hand out.");
        }
        try {
            final Cipher cipher = Cipher.getInstance("AES/CTR/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                new IvParameterSpec(Base64.getDecoder().decode(fragment.path("iv_base64").asString(""))));
            final byte[] plain = cipher.doFinal(file, (int) start, (int) length);
            if (plain.length < ZSTD_MAGIC.length
                    || !Arrays.equals(Arrays.copyOf(plain, ZSTD_MAGIC.length), ZSTD_MAGIC)) {
                return plain;
            }
            try (InputStream in = new ZstdInputStream(new ByteArrayInputStream(plain))) {
                return in.readAllBytes();
            }
        } catch (final GeneralSecurityException | IOException | RuntimeException unreadable) {
            throw StreamingRefusal.badRequest("The file '" + path + "' cannot be read: " + unreadable.getMessage());
        }
    }

    /**
     * Drops a file a channel has loaded.
     *
     * @param path the object's path
     */
    public synchronized void loaded(final String path) {
        final byte[] loaded = files.remove(path);
        heldBytes -= loaded == null ? 0L : loaded.length;
        storedAt.remove(path);
    }
}
