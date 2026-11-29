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

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;

/** The name and the password an {@code Authorization: Basic} header carries. */
public final class BasicCredentials {

    private static final String SCHEME = "basic ";

    private final String user;
    private final String password;

    private BasicCredentials(final String user, final String password) {
        this.user = user;
        this.password = password;
    }

    /**
     * Reads an {@code Authorization} header's value.
     *
     * @param header the value, or null for a request without the header
     * @return the credentials, or null where the value is not a Basic one holding a name and a password
     */
    public static BasicCredentials of(final String header) {
        if (header == null || !header.toLowerCase(Locale.ROOT).startsWith(SCHEME)) {
            return null;
        }
        final String pair;
        try {
            pair = new String(Base64.getDecoder().decode(header.substring(SCHEME.length()).trim()),
                StandardCharsets.UTF_8);
        } catch (final IllegalArgumentException malformed) {
            return null;
        }
        final int colon = pair.indexOf(':');
        return colon < 0 ? null : new BasicCredentials(pair.substring(0, colon), pair.substring(colon + 1));
    }

    /**
     * The header value carrying a name and a password, as a client sends it.
     *
     * @param user     the name
     * @param password the password
     * @return the value of the {@code Authorization} header
     */
    public static String header(final String user, final String password) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    public String getUser() {
        return user;
    }

    public String getPassword() {
        return password;
    }
}
