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

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.CipherInputStream;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The envelope a Snowflake driver encrypts a staged file in: the file under a key of its own (AES/CBC), and that key
 * under the transfer's master key (AES/ECB), both the wrapped key and the initialization vector in the object's
 * metadata.
 */
final class StageCipher {

    private static final String FILE_CIPHER = "AES/CBC/PKCS5Padding";
    private static final String KEY_CIPHER = "AES/ECB/PKCS5Padding";
    private static final String AES = "AES";
    private static final int KEY_BYTES = 16;
    private static final int BLOCK = 16;
    private static final SecureRandom RANDOM = new SecureRandom();

    private StageCipher() {
    }

    /** A new random key, or initialization vector, in Base64. */
    static String randomKey() {
        final byte[] key = new byte[KEY_BYTES];
        RANDOM.nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    /** The size a file of so many bytes has once encrypted. */
    static long encryptedSize(final long size) {
        return (size / BLOCK + 1) * BLOCK;
    }

    /** A file's key as its object's metadata holds it: under the master key. All three in Base64. */
    static String wrap(final String fileKey, final String masterKey) throws IOException {
        return Base64.getEncoder().encodeToString(keyCipher(Cipher.ENCRYPT_MODE, fileKey, masterKey));
    }

    /**
     * The stream encrypted under a file's key.
     *
     * @param plain   the file's bytes
     * @param fileKey the file's key, in Base64
     * @param iv      the initialization vector, in Base64
     * @return the encrypted bytes
     * @throws IOException where the cipher is not there
     */
    static InputStream encrypting(final InputStream plain, final String fileKey, final String iv)
            throws IOException {
        return new CipherInputStream(plain, fileCipher(Cipher.ENCRYPT_MODE, decoded(fileKey), iv));
    }

    /**
     * Writes a received file decrypted.
     *
     * @param encrypted  the received bytes
     * @param plain      where the file's bytes go
     * @param wrappedKey the file's key under the master key, in Base64
     * @param iv         the initialization vector, in Base64
     * @param masterKey  the transfer's master key, in Base64
     * @throws IOException where the bytes are not what such a key encrypted
     */
    static void decrypt(final InputStream encrypted, final OutputStream plain, final String wrappedKey,
                        final String iv, final String masterKey) throws IOException {
        final Cipher cipher = fileCipher(Cipher.DECRYPT_MODE,
            keyCipher(Cipher.DECRYPT_MODE, wrappedKey, masterKey), iv);
        final byte[] buffer = new byte[1 << 16];
        try {
            // Not a CipherInputStream, which ends a file whose last block is damaged as though it were whole.
            for (int read = encrypted.read(buffer); read >= 0; read = encrypted.read(buffer)) {
                final byte[] some = cipher.update(buffer, 0, read);
                if (some != null) {
                    plain.write(some);
                }
            }
            plain.write(cipher.doFinal());
        } catch (final GeneralSecurityException damaged) {
            throw new IOException("The file cannot be decrypted: " + damaged.getMessage(), damaged);
        }
    }

    private static byte[] decoded(final String base64) throws IOException {
        try {
            return Base64.getDecoder().decode(base64);
        } catch (final IllegalArgumentException unreadable) {
            throw new IOException("An encryption key is not Base64", unreadable);
        }
    }

    private static byte[] keyCipher(final int mode, final String key, final String masterKey) throws IOException {
        try {
            final Cipher cipher = Cipher.getInstance(KEY_CIPHER);
            cipher.init(mode, new SecretKeySpec(decoded(masterKey), AES));
            return cipher.doFinal(decoded(key));
        } catch (final GeneralSecurityException unreadable) {
            throw new IOException("The file's key cannot be read: " + unreadable.getMessage(), unreadable);
        }
    }

    private static Cipher fileCipher(final int mode, final byte[] key, final String iv) throws IOException {
        try {
            final Cipher cipher = Cipher.getInstance(FILE_CIPHER);
            cipher.init(mode, new SecretKeySpec(key, AES), new IvParameterSpec(decoded(iv)));
            return cipher;
        } catch (final GeneralSecurityException | IllegalArgumentException unreadable) {
            throw new IOException("The file's key cannot be used: " + unreadable.getMessage(), unreadable);
        }
    }
}
