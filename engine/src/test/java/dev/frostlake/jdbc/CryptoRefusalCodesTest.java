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

package dev.frostlake.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.frostlake.BaseJdbcTest;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/**
 * The refusals of ENCRYPT, DECRYPT and their RAW forms carry their code and SQLSTATE 22023, to the client's driver
 * and to a block's handler alike (live-verified): an algorithm they do not know 100299, a mode 100300, a method text
 * they do not read 100302, an IV of the wrong size 100303, a key of the wrong size 100304, input that is not the
 * method's 100307, a GCM decryption with no tag 100308 and a tag of the wrong size 100309, an AAD beside a mode that
 * takes none 100310 and a decryption that does not verify 100311.
 */
public class CryptoRefusalCodesTest extends BaseJdbcTest {

    private static final String KEY = "TO_BINARY('00112233445566778899aabbccddeeff', 'HEX')";

    private static final String IV = "TO_BINARY('00112233445566778899aabb', 'HEX')";

    private static final String DATA =
        "TO_BINARY('000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f', 'HEX')";

    /** The code, the state and the sentence a statement is refused with. */
    private String refusal(final String sql) {
        final SQLException refused = assertThrows(SQLException.class, new Executable() {
            @Override
            public void execute() throws SQLException {
                statement.execute(sql);
            }
        });
        return refused.getErrorCode() + "|" + refused.getSQLState() + "|" + refused.getMessage();
    }

    /** What a block's handler reads of the statement's refusal: its SQLCODE, SQLSTATE and SQLERRM. */
    private String handled(final String sql) throws SQLException {
        final String block = """
            EXECUTE IMMEDIATE $$
            BEGIN
              %s;
              RETURN 'none';
            EXCEPTION
              WHEN OTHER THEN RETURN SQLCODE || '|' || SQLSTATE || '|' || SQLERRM;
            END;
            $$""".formatted(sql);
        try (ResultSet rows = statement.executeQuery(block)) {
            rows.next();
            return rows.getString(1);
        }
    }

    @Test
    public void decryptRefusals() throws SQLException {
        final String malformed = "100307|22023|Encrypted data input does not comply with the expected input of the"
            + " selected encryption method";
        assertEquals(malformed, refusal("SELECT DECRYPT(TO_BINARY('aa', 'HEX'), PARSE_JSON('1'))"));
        assertEquals(malformed, refusal("SELECT DECRYPT(TO_BINARY('aa', 'HEX'), 'pw')"));
        assertEquals(malformed, refusal("SELECT DECRYPT(TO_BINARY('00', 'HEX'), 'pw', 'x', 'AES-CBC')"));
        assertEquals(malformed, handled("SELECT DECRYPT(TO_BINARY('aa', 'HEX'), 'pw')"));
        assertEquals("100311|22023|Decryption failed. Check encrypted data, key, AAD, or AEAD tag.",
            refusal("SELECT DECRYPT(" + DATA + ", 'pw')"));
        assertEquals("100299|22023|Unsupported encryption algorithm: DES",
            refusal("SELECT DECRYPT(" + DATA + ", 'pw', NULL, 'DES-CBC')"));
        assertEquals("100300|22023|Unsupported encryption mode: XYZ",
            refusal("SELECT DECRYPT(" + DATA + ", 'pw', NULL, 'AES-XYZ')"));
        assertEquals("100302|22023|Malformed encryption method parameter: AES-CBC/PAD:FOO",
            refusal("SELECT DECRYPT(" + DATA + ", 'pw', NULL, 'AES-CBC/PAD:FOO')"));
        assertEquals("100310|22023|Encryption mode CBC does not support AAD",
            refusal("SELECT DECRYPT(" + DATA + ", 'pw', 'aad', 'AES-CBC')"));
    }

    @Test
    public void decryptRawRefusals() {
        assertEquals("100308|22023|Decryption mode requires an AEAD tag as parameter",
            refusal("SELECT DECRYPT_RAW(TO_BINARY('aa', 'HEX'), " + KEY + ", " + IV + ")"));
        assertEquals("100311|22023|Decryption failed. Check encrypted data, key, AAD, or AEAD tag.",
            refusal("SELECT DECRYPT_RAW(TO_BINARY('aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', 'HEX'), " + KEY + ", "
                + IV + ", NULL, 'AES-GCM', " + KEY + ")"));
        assertEquals("100309|22023|Wrong AEAD tag size. Expected 16, but got 2",
            refusal("SELECT DECRYPT_RAW(" + DATA + ", " + KEY + ", " + IV + ", NULL, 'AES-GCM', "
                + "TO_BINARY('0011', 'HEX'))"));
        assertEquals("100304|22023|Key size of 16 bits not found for encryption algorithm AES",
            refusal("SELECT DECRYPT_RAW(" + DATA + ", TO_BINARY('0011', 'HEX'), " + IV + ")"));
        assertEquals("100303|22023|IV/Nonce of size 16 bits needs to be of size of 96 bits for encryption mode GCM",
            refusal("SELECT DECRYPT_RAW(" + DATA + ", " + KEY + ", TO_BINARY('0011', 'HEX'))"));
    }

    @Test
    public void encryptRefusals() throws SQLException {
        assertEquals("100299|22023|Unsupported encryption algorithm: DES",
            refusal("SELECT ENCRYPT('x', 'pw', NULL, 'DES-CBC')"));
        assertEquals("100299|22023|Unsupported encryption algorithm: DES",
            handled("SELECT ENCRYPT('x', 'pw', NULL, 'DES-CBC')"));
        assertEquals("100310|22023|Encryption mode CBC does not support AAD",
            refusal("SELECT ENCRYPT('x', 'pw', 'aad', 'AES-CBC')"));
        assertEquals("100302|22023|Malformed encryption method parameter: AES-CBC/PAD:NONE",
            refusal("SELECT ENCRYPT('x', 'pw', NULL, 'AES-CBC/PAD:NONE')"));
        assertEquals("100304|22023|Key size of 16 bits not found for encryption algorithm AES",
            refusal("SELECT ENCRYPT_RAW(TO_BINARY('aa', 'HEX'), TO_BINARY('0011', 'HEX'), " + IV + ")"));
        assertEquals("100302|22023|Malformed encryption method parameter: AES-ECB/PAD:NONE",
            refusal("SELECT ENCRYPT_RAW(TO_BINARY('aa', 'HEX'), " + KEY + ", " + IV + ", NULL, 'AES-ECB/PAD:NONE')"));
    }
}
