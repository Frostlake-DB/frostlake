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

import dev.frostlake.config.EngineConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * What an engine writes a secret to disk under, when {@code secrets.keyFile} names a key: a secret's value in a
 * snapshot and a statement that sets a secret in the write-ahead log are written encrypted (AES-256-GCM, a nonce
 * to each), and read back with the same key. The key is derived from the text of the file, so the file may hold
 * any text nobody can guess; whoever has the file reads what was written under it, and without it nothing
 * written under it is read.
 */
public final class StoredSecretCipher {

    /** What a text written encrypted begins with; no statement and no value a user gives begins with a NUL. */
    private static final String MARK = "\u0000aes-gcm:";
    private static final byte[] SALT = "frostlake.secrets.keyFile".getBytes(StandardCharsets.UTF_8);
    private static final int ITERATIONS = 200_000;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SecretKeySpec key;

    private StoredSecretCipher(final SecretKeySpec key) {
        this.key = key;
    }

    /**
     * The cipher an engine's configuration asks for.
     *
     * @param config the engine's configuration
     * @return the cipher, or null where the configuration names no key file
     * @throws IllegalArgumentException where the file it names cannot be read or holds no key
     */
    public static StoredSecretCipher of(final EngineConfig config) {
        final String file = config.getSecretsKeyFile();
        if (file.isEmpty()) {
            return null;
        }
        final String text;
        try {
            text = new String(Files.readAllBytes(Paths.get(file)), StandardCharsets.UTF_8).trim();
        } catch (final IOException unreadable) {
            throw new IllegalArgumentException("Cannot read the key file " + EngineConfig.PROP_SECRETS_KEY_FILE
                + " names, " + file + ": " + unreadable.getMessage(), unreadable);
        }
        if (text.isEmpty()) {
            throw new IllegalArgumentException("The key file " + EngineConfig.PROP_SECRETS_KEY_FILE + " names, "
                + file + ", is empty");
        }
        final PBEKeySpec spec = new PBEKeySpec(text.toCharArray(), SALT, ITERATIONS, 256);
        try {
            return new StoredSecretCipher(new SecretKeySpec(
                SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(), "AES"));
        } catch (final GeneralSecurityException unavailable) {
            throw new IllegalStateException("No PBKDF2WithHmacSHA256 in this Java runtime", unavailable);
        } finally {
            spec.clearPassword();
        }
    }

    /** Whether a text was written encrypted. */
    public static boolean isProtected(final String text) {
        return text != null && text.startsWith(MARK);
    }

    /**
     * A text as it is written to disk.
     *
     * @param cipher the engine's cipher, or null where it has none
     * @param text   the text
     * @return the text encrypted, or the text itself where there is no cipher or it is encrypted already
     */
    public static String protect(final StoredSecretCipher cipher, final String text) {
        if (cipher == null || text == null || isProtected(text)) {
            return text;
        }
        final byte[] nonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(nonce);
        try {
            final Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
            aes.init(Cipher.ENCRYPT_MODE, cipher.key, new GCMParameterSpec(TAG_BITS, nonce));
            final byte[] sealed = aes.doFinal(text.getBytes(StandardCharsets.UTF_8));
            final byte[] written = new byte[nonce.length + sealed.length];
            System.arraycopy(nonce, 0, written, 0, nonce.length);
            System.arraycopy(sealed, 0, written, nonce.length, sealed.length);
            return MARK + Base64.getEncoder().encodeToString(written);
        } catch (final GeneralSecurityException failed) {
            throw new IllegalStateException("Cannot encrypt for storage: " + failed.getMessage(), failed);
        }
    }

    /**
     * A text read from disk, as it was before it was written.
     *
     * @param cipher the engine's cipher, or null where it has none
     * @param text   the text read
     * @return the text decrypted where it was written encrypted, the text itself otherwise
     * @throws StoredSecretKeyException where it was written encrypted and there is no cipher, or another key's
     */
    public static String reveal(final StoredSecretCipher cipher, final String text) {
        if (!isProtected(text)) {
            return text;
        }
        if (cipher == null) {
            throw new StoredSecretKeyException("The stored state holds secrets written under a key: set "
                + EngineConfig.PROP_SECRETS_KEY_FILE + " to the key file it was written with", null);
        }
        try {
            final byte[] written = Base64.getDecoder().decode(text.substring(MARK.length()));
            final Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
            aes.init(Cipher.DECRYPT_MODE, cipher.key, new GCMParameterSpec(TAG_BITS, written, 0, NONCE_BYTES));
            return new String(aes.doFinal(written, NONCE_BYTES, written.length - NONCE_BYTES),
                StandardCharsets.UTF_8);
        } catch (final GeneralSecurityException | IllegalArgumentException failed) {
            throw new StoredSecretKeyException("The stored state holds secrets written under another key than the"
                + " one " + EngineConfig.PROP_SECRETS_KEY_FILE + " names", failed);
        }
    }
}
