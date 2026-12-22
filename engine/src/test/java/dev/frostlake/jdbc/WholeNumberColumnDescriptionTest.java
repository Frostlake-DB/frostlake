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
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.frostlake.BaseJdbcTest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A whole-number column is described as the NUMBER it is, whatever integer alias the engine types it with inside: its
 * type name is NUMBER, its code BIGINT, its precision its own, its scale 0 and its display size the precision and a
 * sign.
 */
public class WholeNumberColumnDescriptionTest extends BaseJdbcTest {

    /** The widest whole number, as the driver describes it. */
    private static final String WIDEST = "NUMBER " + Types.BIGINT + " java.lang.Long precision 38 scale 0 size 39"
        + " signed";

    @TempDir
    Path dir;

    /** Each column's type name, code, class, precision, scale, display size and sign, a bar between columns. */
    private String described(final String sql) throws SQLException {
        try (ResultSet rs = statement.executeQuery(sql)) {
            final ResultSetMetaData md = rs.getMetaData();
            final StringBuilder out = new StringBuilder();
            for (int i = 1; i <= md.getColumnCount(); i++) {
                if (i > 1) {
                    out.append(" | ");
                }
                out.append(md.getColumnTypeName(i)).append(' ').append(md.getColumnType(i)).append(' ')
                    .append(md.getColumnClassName(i)).append(" precision ").append(md.getPrecision(i))
                    .append(" scale ").append(md.getScale(i)).append(" size ").append(md.getColumnDisplaySize(i))
                    .append(md.isSigned(i) ? " signed" : " unsigned");
            }
            return out.toString();
        }
    }

    @Test
    public void theFineEpochPartsAreTheWidestNumber() throws SQLException {
        assertEquals(WIDEST + " | " + WIDEST + " | " + WIDEST, described("""
            SELECT DATE_PART(epoch_millisecond, '2020-01-01 10:00:00'::TIMESTAMP_NTZ),
                   DATE_PART(epoch_microsecond, '2020-01-01 10:00:00'::TIMESTAMP_NTZ),
                   DATE_PART(epoch_nanosecond, '2020-01-01 10:00:00'::TIMESTAMP_NTZ)"""));
        assertEquals(WIDEST, described("SELECT EXTRACT(epoch_millisecond FROM '2020-01-01 10:00:00'::TIMESTAMP_LTZ)"));
        try (ResultSet rs = statement.executeQuery(
                "SELECT DATE_PART(epoch_millisecond, '2020-01-01 10:00:00'::TIMESTAMP_NTZ)")) {
            assertTrue(rs.next());
            assertEquals(Long.valueOf(1577872800000L), rs.getObject(1));
            assertEquals(1577872800000L, rs.getLong(1));
        }
    }

    @Test
    public void aMapsSizeIsANumber() throws SQLException {
        assertEquals(WIDEST, described("SELECT MAP_SIZE({'a': 1, 'b': 2}::MAP(VARCHAR, NUMBER))"));
        try (ResultSet rs = statement.executeQuery("SELECT MAP_SIZE({'a': 1, 'b': 2}::MAP(VARCHAR, NUMBER))")) {
            assertTrue(rs.next());
            assertEquals(Long.valueOf(2L), rs.getObject(1));
        }
    }

    @Test
    public void aStagedFilesRowNumberIsANumber() throws SQLException, IOException {
        // A file is staged by the engine's own driver here; the account's driver transfers files its own way.
        Assumptions.assumeFalse(isSnowflakeDriver());
        final Path file = Files.write(dir.resolve("rows.csv"), "a\nb\n".getBytes(StandardCharsets.UTF_8));
        statement.execute("CREATE OR REPLACE STAGE whole_number_stage");
        statement.execute("PUT 'file://" + file + "' @whole_number_stage AUTO_COMPRESS=FALSE");
        final String sql = "SELECT METADATA$FILE_ROW_NUMBER, $1 FROM @whole_number_stage/rows.csv ORDER BY 1";
        assertTrue(described(sql).startsWith(WIDEST + " | VARCHAR "), described(sql));
        try (ResultSet rs = statement.executeQuery(sql)) {
            assertTrue(rs.next());
            assertEquals(Long.valueOf(1L), rs.getObject(1));
            assertEquals("a", rs.getString(2));
            assertTrue(rs.next());
            assertEquals(2L, rs.getLong(1));
            assertEquals("b", rs.getString(2));
        }
    }

    @Test
    public void anIntegerAliasIsItsNumberInEveryPlace() throws SQLException {
        statement.execute("CREATE OR REPLACE TABLE whole_numbers (i INT, b BIGINT, s SMALLINT, t TINYINT, y BYTEINT,"
            + " n NUMBER(10,0))");
        final String ten = "NUMBER " + Types.BIGINT + " java.lang.Long precision 10 scale 0 size 11 signed";
        assertEquals(WIDEST + " | " + WIDEST + " | " + WIDEST + " | " + WIDEST + " | " + WIDEST + " | " + ten,
            described("SELECT i, b, s, t, y, n FROM whole_numbers"));
        assertEquals(WIDEST + " | " + WIDEST, described("SELECT 1::INTEGER, CAST(2 AS BIGINT)"));
        assertEquals(WIDEST + " | " + WIDEST,
            described("SELECT seq, index FROM TABLE(FLATTEN(ARRAY_CONSTRUCT(1, 2)))"));
    }
}
