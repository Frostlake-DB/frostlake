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

package dev.frostlake.metastore;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * The hash the history gives a statement's text: the hex MD5 of the text as written. It is taken of the whole text,
 * which the history itself may keep only the beginning of (see {@link QueryHistory#MAX_TEXT_CHARACTERS}).
 */
public final class QueryTextHash {

    private QueryTextHash() {
    }

    /**
     * A text's hash.
     *
     * @param text the text, or null
     * @return its hash in lower-case hex, or null for no text
     */
    public static String of(final String text) {
        if (text == null) {
            return null;
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("MD5")
                .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException unavailable) {
            return null;
        }
    }
}
