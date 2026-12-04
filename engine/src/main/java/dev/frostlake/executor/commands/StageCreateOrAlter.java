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
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Stage;

import java.util.Locale;

/**
 * What a CREATE OR ALTER STAGE judges of the stage it changes (live-verified, documented). The statement writes the
 * whole stage: a property it leaves out is back at its default - the comment, the file format and copy options, the
 * directory table, the encryption, USE_PRIVATELINK_ENDPOINT - and the stage's tags stay. A temporary statement
 * changes its session's temporary stage, any other the permanent one; where there is none of that lifetime it
 * creates the stage. It refuses what would change more than the stage's properties:
 *
 * <pre>
 *   another storage provider, or a URL for an internal stage
 *       Unsupported feature 'CREATE OR ALTER STAGE change storage provider of external stage'.
 *   no URL for an external stage      Invalid operation Cannot unset property 'URL' in CREATE OR ALTER.
 *   no CREDENTIALS where it has some  Invalid operation Cannot unset property 'CREDENTIALS' in CREATE OR ALTER.
 *   credentials, USE_PRIVATELINK_ENDPOINT = TRUE or another encryption type for an internal stage
 *       Cannot set URL, credentials, or encryption key of an internal or temporary stage.
 * </pre>
 */
final class StageCreateOrAlter {

    private static final String SNOWFLAKE_FULL = "SNOWFLAKE_FULL";

    private StageCreateOrAlter() {
    }

    /**
     * The stage a CREATE OR ALTER changes.
     *
     * @param schema    the stage's schema
     * @param name      its canonical name
     * @param temporary whether the statement is written TEMPORARY
     * @return the stage of that lifetime, or null when the statement creates one
     */
    static Stage existing(final Schema schema, final String name, final boolean temporary) {
        final Stage found = schema.stageFor(name, temporary);
        // Where a session's temporary stages share the schema's names, the stage found may be of the other lifetime.
        return found != null && found.isTemporary() == temporary ? found : null;
    }

    /**
     * Refuses a location on another storage provider than the stage's own, or any location for an internal stage. A
     * location of no known provider is left to the location's own checks.
     *
     * @param stage the stage the statement changes
     * @param url   the location the statement writes, without leading blanks, or null for none
     */
    static void requireSameProvider(final Stage stage, final String url) {
        final String provider = provider(url);
        if (provider == null) {
            return;
        }
        if (stage.getUrl() == null || !provider.equals(provider(stage.getUrl()))) {
            throw new RuntimeException(
                "Unsupported feature 'CREATE OR ALTER STAGE change storage provider of external stage'.");
        }
    }

    /**
     * Refuses a statement that would take away what the stage must keep, or give an internal stage what it cannot
     * have.
     *
     * @param stage          the stage the statement changes
     * @param url            the location the statement writes, or null for none
     * @param credentials    whether it writes CREDENTIALS
     * @param privateLink    whether it writes USE_PRIVATELINK_ENDPOINT = TRUE
     * @param encryptionType the encryption type it writes, or null for none
     */
    static void requireKept(final Stage stage, final String url, final boolean credentials,
                            final boolean privateLink, final String encryptionType) {
        if (stage.getUrl() != null) {
            if (url == null) {
                throw unset("URL");
            }
            if (stage.hasCredentials() && !credentials) {
                throw unset("CREDENTIALS");
            }
            return;
        }
        final String held = stage.getEncryptionType() == null ? SNOWFLAKE_FULL : stage.getEncryptionType();
        final String written = encryptionType == null ? SNOWFLAKE_FULL : encryptionType;
        if (credentials || privateLink || !held.equalsIgnoreCase(written)) {
            throw new RuntimeException(SqlCompilationError.of(
                "Cannot set URL, credentials, or encryption key of an internal or temporary stage."));
        }
    }

    /**
     * Refuses USE_PRIVATELINK_ENDPOINT, TRUE or FALSE, for a stage whose storage private connectivity does not reach
     * on this platform: an internal stage and an Azure one (live-verified).
     *
     * @param url the location, without leading blanks, or null for an internal stage
     */
    static void requirePrivateLinkLocation(final String url) {
        final String kind = url == null ? "Internal Snowflake Stage"
            : "azure".equals(provider(url)) ? "Azure Storage" : null;
        if (kind != null) {
            throw new RuntimeException(SqlCompilationError.PREFIX + " Privatelink endpoints are not supported with '"
                + kind + "' locations on 'aws' platform.");
        }
    }

    private static RuntimeException unset(final String property) {
        return new RuntimeException(SqlCompilationError.of("Invalid operation Cannot unset property '" + property
            + "' in CREATE OR ALTER."));
    }

    /** The storage provider a location's scheme names, in any case, or null for none known. */
    private static String provider(final String url) {
        if (url == null) {
            return null;
        }
        final int end = url.indexOf("://");
        if (end < 0) {
            return null;
        }
        final String scheme = url.substring(0, end).toLowerCase(Locale.ROOT);
        switch (scheme) {
            case "s3":
            case "s3gov":
            case "s3china":
            case "s3compat":
            case "azure":
            case "gcs":
                return scheme;
            default:
                return null;
        }
    }
}
