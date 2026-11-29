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
package dev.frostlake.security;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * A password as the catalog keeps it: not the password but a salted, slow hash of it, from which the password is
 * not read back. The kept text is {@code pbkdf2-sha256$<iterations>$<salt>$<hash>}, the salt and the hash in
 * Base64, so that a hash carries what it takes to check a password against it and the cost may be raised without
 * losing the hashes already kept.
 */
public final class PasswordHash {

    private static final String SCHEME = "pbkdf2-sha256";
    private static final String ALGORITHM = "PBKDF2WithHmacSHA256";
    private static final int ITERATIONS = 120_000;
    private static final int SALT_BYTES = 16;
    private static final int HASH_BITS = 256;
    private static final SecureRandom RANDOM = new SecureRandom();
    /** What a password is checked against where there is none to check, so that the check takes as long. */
    private static final String NOBODYS = of("");

    private PasswordHash() {
    }

    /**
     * Hashes a password under a salt of its own.
     *
     * @param password the password
     * @return the text to keep in its place
     */
    public static String of(final String password) {
        final byte[] salt = new byte[SALT_BYTES];
        RANDOM.nextBytes(salt);
        return SCHEME + "$" + ITERATIONS + "$" + Base64.getEncoder().encodeToString(salt) + "$"
            + Base64.getEncoder().encodeToString(derive(password, salt, ITERATIONS));
    }

    /**
     * What to keep for a text a snapshot held: the text where it is a hash already, the hash of it where it is a
     * password written before passwords were hashed.
     *
     * @param kept the snapshot's text; null or empty for no password
     * @return the hash to keep, or the text itself where it stands for no password
     */
    public static String ofKept(final String kept) {
        if (kept == null || kept.isEmpty() || parts(kept) != null) {
            return kept;
        }
        return of(kept);
    }

    /**
     * Whether a password is the one a hash was made of. A text that is no hash matches nothing, and the check
     * takes as long as one against a hash.
     *
     * @param kept     the kept hash; may be null
     * @param password the password offered; may be null
     * @return whether they match
     */
    public static boolean matches(final String kept, final String password) {
        final String[] parts = kept == null ? null : parts(kept);
        final String[] checked = parts != null ? parts : parts(NOBODYS);
        final byte[] salt = Base64.getDecoder().decode(checked[2]);
        final byte[] expected = Base64.getDecoder().decode(checked[3]);
        final byte[] offered = derive(password == null ? "" : password, salt, Integer.parseInt(checked[1]));
        return MessageDigest.isEqual(expected, offered) && parts != null && password != null;
    }

    /** The four parts of a kept hash, or null where the text is none. */
    private static String[] parts(final String kept) {
        final String[] parts = kept.split("\\$");
        if (parts.length != 4 || !SCHEME.equals(parts[0])) {
            return null;
        }
        try {
            if (Integer.parseInt(parts[1]) <= 0 || Base64.getDecoder().decode(parts[2]).length == 0
                    || Base64.getDecoder().decode(parts[3]).length == 0) {
                return null;
            }
        } catch (final IllegalArgumentException notAHash) {
            return null;
        }
        return parts;
    }

    private static byte[] derive(final String password, final byte[] salt, final int iterations) {
        final PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, iterations, HASH_BITS);
        try {
            return SecretKeyFactory.getInstance(ALGORITHM).generateSecret(spec).getEncoded();
        } catch (final GeneralSecurityException unavailable) {
            throw new IllegalStateException("No " + ALGORITHM + " in this Java runtime", unavailable);
        } finally {
            spec.clearPassword();
        }
    }
}
