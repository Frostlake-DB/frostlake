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

package dev.frostlake.constraints;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A foreign key's listed parent key is the key of the table it references, not of a like-named table beside it. */
public class ForeignKeyParentListingTest extends BaseDatabaseTest {

    @BeforeEach
    public void tables() {
        engine.execute("CREATE SCHEMA test_db.other");
        engine.execute("CREATE DATABASE db2");
        engine.execute("""
            CREATE TABLE test_db.other.parent (oid INT CONSTRAINT pk_other PRIMARY KEY,
              u INT CONSTRAINT uq_other UNIQUE)""");
        engine.execute("CREATE TABLE db2.public.parent (x INT CONSTRAINT pk_db2 PRIMARY KEY)");
        engine.execute("USE SCHEMA test_db.test_schema");
        engine.execute("CREATE TABLE parent (id INT CONSTRAINT pk_here PRIMARY KEY)");
        engine.execute("""
            CREATE TABLE child (a INT CONSTRAINT fk_a REFERENCES test_db.other.parent(oid), b INT, c INT, d INT,
              CONSTRAINT fk_b FOREIGN KEY (b) REFERENCES test_db.other.parent(u),
              CONSTRAINT fk_c FOREIGN KEY (c) REFERENCES parent(id),
              CONSTRAINT fk_d FOREIGN KEY (d) REFERENCES db2.public.parent(x))""");
    }

    private static List<String> read(final ResultSet result, final String... columns) {
        final List<String> rows = new ArrayList<>();
        for (final Row row : result.getRows()) {
            final StringBuilder text = new StringBuilder();
            for (final String column : columns) {
                text.append(text.length() == 0 ? "" : " ").append(row.getValue(result.getColumnIndex(column)));
            }
            rows.add(text.toString());
        }
        return rows;
    }

    @Test
    public void referentialConstraintsNamesTheReferencedKeyAndItsSchema() {
        assertEquals(List.of("TEST_SCHEMA FK_A TEST_DB OTHER PK_OTHER", "TEST_SCHEMA FK_B TEST_DB OTHER UQ_OTHER",
                "TEST_SCHEMA FK_C TEST_DB TEST_SCHEMA PK_HERE", "TEST_SCHEMA FK_D DB2 PUBLIC PK_DB2"),
            read(engine.executeQuery("""
                SELECT * FROM test_db.information_schema.referential_constraints ORDER BY constraint_name"""),
                "CONSTRAINT_SCHEMA", "CONSTRAINT_NAME", "UNIQUE_CONSTRAINT_CATALOG", "UNIQUE_CONSTRAINT_SCHEMA",
                "UNIQUE_CONSTRAINT_NAME"));
    }

    @Test
    public void showImportedKeysNamesTheReferencedKeyAndItsColumn() {
        final List<String> keys = read(engine.executeQuery("SHOW IMPORTED KEYS IN TABLE child"),
            "fk_name", "pk_database_name", "pk_schema_name", "pk_column_name", "pk_name");
        keys.sort(null);
        assertEquals(List.of("FK_A TEST_DB OTHER OID PK_OTHER", "FK_B TEST_DB OTHER U UQ_OTHER",
            "FK_C TEST_DB TEST_SCHEMA ID PK_HERE", "FK_D DB2 PUBLIC X PK_DB2"), keys);
    }

    @Test
    public void showExportedKeysNamesTheReferencedKeyAndItsColumn() {
        final List<String> keys = read(engine.executeQuery("SHOW EXPORTED KEYS IN TABLE test_db.other.parent"),
            "fk_name", "pk_schema_name", "pk_column_name", "pk_name");
        keys.sort(null);
        assertEquals(List.of("FK_A OTHER OID PK_OTHER", "FK_B OTHER U UQ_OTHER"), keys);
        assertEquals(List.of("FK_C TEST_SCHEMA ID PK_HERE"), read(engine.executeQuery(
            "SHOW EXPORTED KEYS IN TABLE test_db.test_schema.parent"),
            "fk_name", "pk_schema_name", "pk_column_name", "pk_name"));
    }
}
