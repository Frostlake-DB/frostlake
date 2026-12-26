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
package dev.frostlake.executor.udf;

import dev.frostlake.executor.QueryExecutor;
import dev.frostlake.executor.StagePathSegments;
import dev.frostlake.functions.scalar.file.BuildScopedFileUrl;
import dev.frostlake.functions.scalar.file.BuildStageFileUrl;
import dev.frostlake.functions.scalar.file.NamedStage;
import dev.frostlake.functions.scalar.file.PresignedUrls;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;

/**
 * Reads a staged file for a handler running in the engine, as Snowpark's {@code SnowflakeFile.open} and
 * {@code session.file} read one (live-verified): a location is a stage path ({@code @st/a.txt},
 * {@code @DB.SCHEMA.ST/dir/f.txt}), a scoped URL from BUILD_SCOPED_FILE_URL, or a stage file URL from
 * BUILD_STAGE_FILE_URL. A reader that requires a scoped URL refuses the other two.
 *
 * <p>The answer is a value, never an exception, since a host exception crossing into a guest language's frame trips
 * the polyglot runtime's checks: {@code ok:<base64 bytes>}, {@code scoped:<message>} for a location that is not
 * a scoped URL where one is required, or {@code missing:<message>} for a file that is not there.
 */
public final class StagedFileReader {

    /**
     * @param location           where the file is
     * @param requireScopedUrl   whether only a scoped URL may be read
     * @return the answer, as the class describes it
     */
    public String read(final String location, final boolean requireScopedUrl) {
        final String written = location == null ? "" : location.trim();
        final int context = written.indexOf(BuildStageFileUrl.CONTEXT);
        final boolean url = written.startsWith("http://") || written.startsWith("https://");
        final String[] segments = url && context >= 0
            ? written.substring(context + BuildStageFileUrl.CONTEXT.length()).split("/", -1) : new String[0];
        final boolean scoped = segments.length == 3;
        if (requireScopedUrl && !scoped) {
            return "scoped:Url should be a scoped URL. If you are expecting an owner file here indicate so in the SDK."
                + " for file '" + written + "'";
        }
        final Path file;
        if (scoped) {
            file = scopedFile(segments[2]);
        } else if (url) {
            file = stageFileUrlTarget(segments);
        } else if (written.startsWith("@")) {
            file = ImportDirectory.localFileOf(written);
        } else {
            file = null;
        }
        if (file == null || !Files.isRegularFile(file)) {
            return "missing:File does not exist or not authorized for file '" + written + "'";
        }
        try {
            return "ok:" + Base64.getEncoder().encodeToString(Files.readAllBytes(file));
        } catch (final IOException failed) {
            return "missing:File does not exist or not authorized for file '" + written + "'";
        }
    }

    /** The file a scoped URL's token signs, or null for a token that is malformed, forged or expired. */
    private static Path scopedFile(final String segment) {
        final String token = BuildScopedFileUrl.tokenOf(segment);
        final long[] expiry = new long[1];
        final Path signed = token == null ? null : PresignedUrls.verify(token, expiry);
        if (signed == null || Instant.now().getEpochSecond() > expiry[0]) {
            return null;
        }
        return StagePathSegments.ownFileOf(signed);
    }

    /** The file a stage file URL names, {@code <database>/<schema>/<stage>/<path>}, or null. */
    private static Path stageFileUrlTarget(final String[] segments) {
        final ImportLocalizer localizer = JarHandlerLoader.currentLocalizer();
        if (segments.length < 4 || !(localizer instanceof QueryExecutor)) {
            return null;
        }
        final StringBuilder relative = new StringBuilder();
        for (int i = 3; i < segments.length; i++) {
            relative.append(i > 3 ? "/" : "").append(URLDecoder.decode(segments[i], StandardCharsets.UTF_8));
        }
        final NamedStage stage = ((QueryExecutor) localizer).namedStage(name(segments[0]), name(segments[1]),
            name(segments[2]));
        return stage == null ? null : stage.fileAt(relative.toString());
    }

    /** A name a URL segment spells: decoded, and a quoted name unquoted. */
    private static String name(final String segment) {
        final String spelled = URLDecoder.decode(segment, StandardCharsets.UTF_8);
        if (spelled.length() >= 2 && spelled.startsWith("\"") && spelled.endsWith("\"")) {
            return spelled.substring(1, spelled.length() - 1).replace("\"\"", "\"");
        }
        return spelled;
    }
}
