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

package dev.frostlake.executor.commands;

import dev.frostlake.executor.SqlCompilationError;

import java.util.Locale;

/**
 * What an S3 (S3-compatible storage too), GCS or Azure stage location must spell before a stage may stand on it, as CREATE STAGE and ALTER
 * STAGE ... SET URL judge it (live-verified). The scheme, in any case, is followed by {@code //}, or the location is
 * no URL at all: {@code invalid URL: s3:x/}. The bucket, everything up to the next slash, is not empty and holds only
 * letters, digits, hyphens, periods and underscores; any other character, a space or a {@code ?} included, is refused
 * in the account's own sentence, which names the bucket as written. An Azure location names a storage account's host
 * and a container (see requireAzure).
 */
final class CloudStageUrls {

    /** The schemes whose location starts with a bucket. */
    private static final String[] BUCKET_SCHEMES = {"s3", "s3gov", "s3china", "s3compat", "gcs"};

    /** The one Azure endpoint a stage stands on: the blob service of the public cloud. */
    private static final String AZURE_BLOB = "blob.core.windows.net";

    /** The Data Lake endpoint, which the account knows and refuses by its name. */
    private static final String AZURE_DATA_LAKE = "dfs.core.windows.net";

    /** The blob endpoints of the Government and China clouds, refused for this deployment. */
    private static final String AZURE_GOVERNMENT_BLOB = "blob.core.usgovcloudapi.net";
    private static final String AZURE_CHINA_BLOB = "blob.core.chinacloudapi.cn";

    private CloudStageUrls() {
    }

    /**
     * Refuse a location no stage can stand on, as CREATE STAGE judges it and as ALTER STAGE ... SET URL judges it
     * before the stage is looked up (live-verified): the empty text and a scheme the account knows no storage of are
     * {@code invalid URL prefix found in: '<url>'}, a text without {@code ://} is {@code invalid URL: <url>}, and a
     * cloud location is then judged by {@link #require}, an Azure endpoint only when asked: ALTER judges the endpoint
     * once the stage is found. A local location ({@code file://}) is the engine's own
     * opt-in: without it {@code file:///dir} is an unknown prefix and {@code file://host} no URL.
     *
     * @param url        the location as the statement writes it, or null for none
     * @param localFiles whether the engine takes local locations ({@code stage.file.urlEnabled})
     * @param endpoint   whether an Azure location's endpoint is judged too
     */
    static void requireLocation(final String url, final boolean localFiles, final boolean endpoint) {
        if (url == null) {
            return;
        }
        final int separator = url.indexOf("://");
        final int colon = url.indexOf(':');
        final String scheme = colon > 0 ? url.substring(0, colon) : "";
        final boolean cloud = "azure".equalsIgnoreCase(scheme) || isBucketScheme(scheme);
        if (!localFiles) {
            if (url.isEmpty()) {
                throw invalidPrefix(url);
            }
            if (separator < 0) {
                throw new RuntimeException(SqlCompilationError.of("invalid URL: " + url));
            }
            if (url.startsWith("file:///")) {
                throw invalidPrefix(url);
            }
            if (url.startsWith("file://")) {
                throw new RuntimeException(SqlCompilationError.of("invalid URL: " + url));
            }
        }
        if (separator >= 0 && !cloud && !"file".equalsIgnoreCase(scheme)) {
            throw invalidPrefix(url);
        }
        judge(url, endpoint);
    }

    /**
     * Refuse a location on S3 in the Government cloud, which a CREATE STAGE judges last of its location's checks:
     * {@code on non-Government deployments, using an S3GOV storage location is not allowed.} An ALTER STAGE ... SET
     * URL takes such a location (live-verified).
     *
     * @param url the location as the statement writes it, or null for none
     */
    static void requireDeployment(final String url) {
        if (url != null && url.regionMatches(true, 0, "s3gov://", 0, 8)) {
            throw new RuntimeException(SqlCompilationError.PREFIX
                + " on non-Government deployments, using an S3GOV storage location is not allowed.");
        }
    }

    /**
     * A stage location without the blanks written ahead of it - spaces, tabs, line breaks - which a CREATE STAGE and
     * an ALTER STAGE ... SET URL read past: {@code URL = ' s3://bucket/'} stands on {@code s3://bucket/}, and a
     * refusal names the location without them (live-verified). A location of blanks alone is kept as written.
     *
     * @param url the location as the statement writes it, or null for none
     * @return the location from its first other character, or null for none
     */
    static String withoutLeadingBlanks(final String url) {
        if (url == null) {
            return null;
        }
        int start = 0;
        while (start < url.length() && url.charAt(start) <= ' ') {
            start++;
        }
        return start == url.length() ? url : url.substring(start);
    }

    /**
     * Refuse a local location written after blanks, named as written: {@code ' file:///tmp/x/'} is an unknown prefix
     * whatever the engine takes (live-verified).
     *
     * @param written the location as the statement writes it, or null for none
     */
    static void refuseBlankLedLocalLocation(final String written) {
        final String judged = withoutLeadingBlanks(written);
        if (judged != null && judged.length() < written.length() && judged.regionMatches(true, 0, "file:", 0, 5)) {
            throw invalidPrefix(written);
        }
    }

    private static RuntimeException invalidPrefix(final String url) {
        return new RuntimeException(SqlCompilationError.of("invalid URL prefix found in: '" + url + "'"));
    }

    /**
     * Refuse a stage location an S3 or GCS stage cannot stand on; any other location passes untouched.
     *
     * @param url the location as the statement writes it, or null for none
     */
    static void require(final String url) {
        judge(url, true);
    }

    private static void judge(final String url, final boolean endpoint) {
        if (url == null) {
            return;
        }
        final int colon = url.indexOf(':');
        final boolean azure = colon > 0 && "azure".equalsIgnoreCase(url.substring(0, colon));
        if (colon <= 0 || !azure && !isBucketScheme(url.substring(0, colon))) {
            return;
        }
        if (!url.startsWith("//", colon + 1)) {
            throw new RuntimeException(SqlCompilationError.of("invalid URL: " + url));
        }
        final int start = colon + 3;
        if (azure) {
            requireAzure(url, start, endpoint);
            return;
        }
        final int slash = url.indexOf('/', start);
        final String bucket = slash < 0 ? url.substring(start) : url.substring(start, slash);
        if (!isBucketName(bucket)) {
            throw new RuntimeException("Bucket name '" + bucket + "' in the stage location is not supported. Valid"
                + " bucket names must consist of lowercase letters, digits, hyphens '-', and periods '.'.");
        }
    }

    /**
     * An Azure location is {@code azure://<account>.<endpoint>/<container>}, a path after it optional: a location
     * without a storage account, an endpoint or a container is "Invalid location format or value '…'.". The endpoint,
     * in any case, is then the public cloud's blob service: the Data Lake endpoint is "Provided Azure storage endpoint
     * 'dfs.core.windows.net' is currently not supported.", a Government or China cloud's blob service is refused for
     * this deployment, and any other host is named whole as an unsupported endpoint (live-verified).
     *
     * @param url      the location as written
     * @param start    where its host starts, after the {@code //}
     * @param endpoint whether the endpoint is judged, or the location's format alone
     */
    private static void requireAzure(final String url, final int start, final boolean endpoint) {
        final int slash = url.indexOf('/', start);
        final String host = slash < 0 ? url.substring(start) : url.substring(start, slash);
        final int containerEnd = slash < 0 ? -1 : url.indexOf('/', slash + 1);
        final String container = slash < 0 ? ""
            : containerEnd < 0 ? url.substring(slash + 1) : url.substring(slash + 1, containerEnd);
        final int dot = host.indexOf('.');
        if (dot <= 0 || dot == host.length() - 1 || container.isEmpty()) {
            throw new RuntimeException(SqlCompilationError.of("Invalid location format or value '" + url + "'."));
        }
        if (!endpoint) {
            return;
        }
        final String named = host.substring(dot + 1);
        final String lower = named.toLowerCase(Locale.ROOT);
        if (AZURE_BLOB.equals(lower)) {
            return;
        }
        if (AZURE_DATA_LAKE.equals(lower)) {
            throw new RuntimeException(SqlCompilationError.of("Provided Azure storage endpoint '" + named
                + "' is currently not supported."));
        }
        if (AZURE_GOVERNMENT_BLOB.equals(lower)) {
            throw new RuntimeException(SqlCompilationError.PREFIX
                + " on non-Government deployments, using an Azure Government storage location is not allowed.");
        }
        if (AZURE_CHINA_BLOB.equals(lower)) {
            throw new RuntimeException(SqlCompilationError.PREFIX
                + " on non-China deployments, using an Azure China storage location is not allowed.");
        }
        throw new RuntimeException(SqlCompilationError.of("Provided Azure storage endpoint '" + host
            + "' is currently not supported."));
    }

    private static boolean isBucketScheme(final String scheme) {
        final String lower = scheme.toLowerCase(Locale.ROOT);
        for (final String bucketScheme : BUCKET_SCHEMES) {
            if (bucketScheme.equals(lower)) {
                return true;
            }
        }
        return false;
    }

    /** Letters of any case and script, digits, hyphens, periods and underscores, at least one of them. */
    private static boolean isBucketName(final String bucket) {
        if (bucket.isEmpty()) {
            return false;
        }
        for (int i = 0; i < bucket.length(); i++) {
            final char c = bucket.charAt(i);
            if (!Character.isLetterOrDigit(c) && c != '-' && c != '.' && c != '_') {
                return false;
            }
        }
        return true;
    }
}
