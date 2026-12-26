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

package dev.frostlake;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

/**
 * Exposes the build version, stamped in at package time by Maven resource filtering
 * ({@code frostlake-version.properties} carries {@code version=${project.version}}). It therefore always
 * matches the built artifact's version. Falls back to {@link #FALLBACK_VERSION} when the filtered resource
 * is absent or unresolved (e.g. running from sources that were never processed through Maven).
 */
public final class BuildInfo {

    /** Shown when no filtered version resource is on the classpath. */
    public static final String FALLBACK_VERSION = "dev";

    private static final String VERSION = loadVersion();

    private BuildInfo() {
    }

    /** The build version (e.g. {@code "0.1.0-SNAPSHOT"}), or {@link #FALLBACK_VERSION} if it cannot be read. */
    public static String version() {
        return VERSION;
    }

    /**
     * One of a version's numbers: the major for 0, the minor for 1, as {@code 0.7.1-SNAPSHOT} holds 0 and 7.
     *
     * @param version a version text
     * @param index   which of its dot-separated numbers, from 0
     * @return the number, or 0 where the text holds none there, as {@link #FALLBACK_VERSION} holds none
     */
    public static int versionPart(final String version, final int index) {
        int part = 0;
        int value = 0;
        boolean digits = false;
        for (int i = 0; version != null && i <= version.length(); i++) {
            final char c = i < version.length() ? version.charAt(i) : '.';
            if (c >= '0' && c <= '9' && value < 100_000_000) {
                value = value * 10 + (c - '0');
                digits = true;
            } else if (c == '.' && part < index && digits) {
                part++;
                value = 0;
                digits = false;
            } else {
                return part == index && digits ? value : 0;
            }
        }
        return 0;
    }

    private static String loadVersion() {
        try (final InputStream in = BuildInfo.class.getResourceAsStream("/frostlake-version.properties")) {
            if (in == null) {
                return FALLBACK_VERSION;
            }
            final Properties props = new Properties();
            props.load(in);
            final String value = props.getProperty("version");
            // Guard against an unfiltered build (placeholder left verbatim) or a blank value.
            if (value == null || value.isEmpty() || value.startsWith("${")) {
                return FALLBACK_VERSION;
            }
            return value;
        } catch (final IOException e) {
            return FALLBACK_VERSION;
        }
    }
}
