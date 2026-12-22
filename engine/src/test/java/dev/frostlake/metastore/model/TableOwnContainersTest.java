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

package dev.frostlake.metastore.model;

import dev.frostlake.BaseDatabaseTest;

import java.util.Locale;

import dev.frostlake.storage.ResultSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A table makes each of its rarely used containers - constraints and their names, contacts, stage options, search
 * optimization - with the first entry, so a plain table answers every reading of them as empty, takes its first
 * entry of each as a table that had the container from the start would, and a copy of it carries them over.
 */
public class TableOwnContainersTest extends BaseDatabaseTest {

    private String ddl(final String table) {
        return String.valueOf(engine.execute("SELECT GET_DDL('TABLE', '" + table + "')").getResultSets().get(0)
            .getRows().get(0).getValues().get(0));
    }

    /** What SHOW TABLES lists for a table's search optimization. */
    private String searchOptimization(final String table) {
        final ResultSet tables = engine.executeQuery("SHOW TABLES LIKE '" + table + "'");
        return cell(tables, soleRowWhere(tables, "name", table.toUpperCase(Locale.ROOT)), "search_optimization");
    }

    private int listed(final String sql) {
        return engine.execute(sql).getResultSets().get(0).getRows().size();
    }

    @Test
    public void aPlainTableReadsAsHavingNoneOfThem() {
        engine.execute("CREATE TABLE plain (a INT, b VARCHAR)");
        assertEquals(0, listed("SHOW PRIMARY KEYS IN TABLE plain"));
        assertEquals(0, listed("SHOW UNIQUE KEYS IN TABLE plain"));
        assertEquals(0, listed("SHOW IMPORTED KEYS IN TABLE plain"));
        final String ddl = ddl("plain").toUpperCase(Locale.ROOT);
        assertFalse(ddl.contains("CONSTRAINT"));
        assertFalse(ddl.contains("PRIMARY KEY"));
        engine.execute("ALTER TABLE plain DROP COLUMN b");
        engine.execute("ALTER TABLE plain RENAME COLUMN a TO c");
        engine.execute("CREATE TABLE plain2 CLONE plain");
        engine.execute("CREATE TABLE plain3 LIKE plain");
        assertEquals(0, listed("SHOW PRIMARY KEYS IN TABLE plain2"));
        assertEquals(0, listed("SHOW UNIQUE KEYS IN TABLE plain3"));
        assertEquals("SQL compilation error:\nconstraint 'NOSUCH' does not exist", assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute("ALTER TABLE plain DROP CONSTRAINT nosuch");
            }
        }).getMessage());
        assertEquals("SQL compilation error:\nconstraint 'primary key' does not exist", assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute("ALTER TABLE plain DROP PRIMARY KEY");
            }
        }).getMessage());
    }

    @Test
    public void theFirstConstraintOfEachKindIsKeptAndCopied() {
        engine.execute("CREATE TABLE parent (id INT)");
        engine.execute("ALTER TABLE parent ADD CONSTRAINT pk_parent PRIMARY KEY (id)");
        engine.execute("CREATE TABLE child (id INT, parent_id INT, code VARCHAR, n INT)");
        engine.execute("ALTER TABLE child ADD CONSTRAINT pk_child PRIMARY KEY (id)");
        engine.execute("ALTER TABLE child ADD CONSTRAINT uq_code UNIQUE (code)");
        engine.execute("ALTER TABLE child ADD CONSTRAINT fk_parent FOREIGN KEY (parent_id) REFERENCES parent (id)");
        assertEquals(1, listed("SHOW PRIMARY KEYS IN TABLE child"));
        assertEquals(1, listed("SHOW UNIQUE KEYS IN TABLE child"));
        assertEquals(1, listed("SHOW IMPORTED KEYS IN TABLE child"));
        engine.execute("CREATE TABLE child2 CLONE child");
        engine.execute("CREATE TABLE child3 LIKE child");
        for (final String copy : new String[] {"child2", "child3"}) {
            final String ddl = ddl(copy).toUpperCase(Locale.ROOT);
            assertTrue(ddl.contains("PK_CHILD"), ddl);
            assertTrue(ddl.contains("UQ_CODE"), ddl);
        }
        assertTrue(ddl("child2").toUpperCase(Locale.ROOT).contains("FK_PARENT"));
        engine.execute("ALTER TABLE child RENAME COLUMN code TO code2");
        assertTrue(ddl("child").toUpperCase(Locale.ROOT).contains("CODE2"));
        engine.execute("ALTER TABLE child DROP CONSTRAINT uq_code");
        engine.execute("ALTER TABLE child DROP CONSTRAINT fk_parent");
        engine.execute("ALTER TABLE child DROP PRIMARY KEY");
        assertEquals(0, listed("SHOW PRIMARY KEYS IN TABLE child"));
        assertEquals(0, listed("SHOW UNIQUE KEYS IN TABLE child"));
        assertEquals(0, listed("SHOW IMPORTED KEYS IN TABLE child"));
        assertEquals(1, listed("SHOW PRIMARY KEYS IN TABLE child2"));
        engine.execute("ALTER TABLE child ADD CONSTRAINT uq_n UNIQUE (n)");
        assertEquals(1, listed("SHOW UNIQUE KEYS IN TABLE child"));
    }

    @Test
    public void inlineKeysNameThemselvesOnFirstReading() {
        engine.execute("CREATE TABLE keyed (id INT PRIMARY KEY, code VARCHAR UNIQUE)");
        final String first = ddl("keyed");
        assertEquals(first, ddl("keyed"));
        assertEquals(1, listed("SHOW PRIMARY KEYS IN TABLE keyed"));
        assertEquals(1, listed("SHOW UNIQUE KEYS IN TABLE keyed"));
        engine.execute("CREATE TABLE keyed2 CLONE keyed");
        assertEquals(1, listed("SHOW UNIQUE KEYS IN TABLE keyed2"));
    }

    @Test
    public void aTableKeepsItsFirstStageOptionsAndSearchOptimization() {
        engine.execute("CREATE TABLE staged (a INT, b VARCHAR) STAGE_FILE_FORMAT = (TYPE = CSV SKIP_HEADER = 1)");
        engine.execute("CREATE TABLE bare (a INT, b VARCHAR)");
        engine.execute("ALTER TABLE bare SET STAGE_COPY_OPTIONS = (ON_ERROR = SKIP_FILE)");
        engine.execute("ALTER TABLE bare SET STAGE_FILE_FORMAT = (TYPE = CSV SKIP_HEADER = 2)");
        engine.execute("ALTER TABLE bare ADD SEARCH OPTIMIZATION ON EQUALITY(a)");
        engine.execute("ALTER TABLE bare DROP SEARCH OPTIMIZATION ON EQUALITY(a)");
        assertEquals("OFF", searchOptimization("bare"));
        engine.execute("ALTER TABLE bare ADD SEARCH OPTIMIZATION");
        assertEquals("ON", searchOptimization("bare"));
        engine.execute("CREATE TABLE bare2 CLONE bare");
        assertEquals("ON", searchOptimization("bare2"));
        engine.execute("ALTER TABLE bare DROP SEARCH OPTIMIZATION");
        assertEquals("OFF", searchOptimization("bare"));
        engine.execute("ALTER TABLE staged ADD SEARCH OPTIMIZATION ON EQUALITY(b)");
        engine.execute("CREATE TABLE staged2 CLONE staged");
        assertEquals("ON", searchOptimization("staged2"));
    }
}
