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

package dev.frostlake.ddl;

import dev.frostlake.BaseDatabaseTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@code ALTER TABLE … RENAME CONSTRAINT} finds a CHECK constraint by its name as it finds a key, and GET_DDL
 * lists a CHECK an ALTER TABLE added after the constraints the table had, in the order they were created.
 */
public class RenameCheckConstraintTest extends BaseDatabaseTest {

    private String refusalOf(final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        }, sql).getMessage();
    }

    private String ddl(final String table) {
        return String.valueOf(engine.executeQuery("SELECT GET_DDL('TABLE', '" + table + "')").getRows().get(0)
            .getValue(0));
    }

    @Test
    public void aCheckAddedLaterIsRenamedAndListedLast() {
        engine.execute("CREATE TABLE u (a INT, b INT, CONSTRAINT k UNIQUE (a))");
        engine.execute("ALTER TABLE u ADD CONSTRAINT k2 UNIQUE (b)");
        engine.execute("ALTER TABLE u ADD CONSTRAINT ck CHECK (a > 0) ENABLE NOVALIDATE");
        engine.execute("ALTER TABLE u RENAME CONSTRAINT ck TO ck2");
        assertEquals("create or replace TABLE U (\n\tA NUMBER(38,0),\n\tB NUMBER(38,0),\n\tconstraint K unique (A),\n"
            + "\tconstraint K2 unique (B),\n\tconstraint CK2 check (a > 0)\n);", ddl("u"));
    }

    @Test
    public void aCheckTheTableWasCreatedWithIsRenamedWhereItStands() {
        engine.execute("CREATE TABLE c (a INT, CONSTRAINT ck CHECK (a > 0), CONSTRAINT pk PRIMARY KEY (a))");
        final String before = ddl("c");
        engine.execute("ALTER TABLE c RENAME CONSTRAINT ck TO positive");
        assertEquals(before.replace("constraint CK check", "constraint POSITIVE check"), ddl("c"));
        // The check is the same check under its new name: the old name is free and the new one is found.
        assertEquals("SQL compilation error:\nconstraint 'CK' does not exist",
            refusalOf("ALTER TABLE c RENAME CONSTRAINT ck TO other"));
        engine.execute("ALTER TABLE c DROP CONSTRAINT positive");
        assertEquals(before.replace("\tconstraint CK check (a > 0),\n", ""), ddl("c"));
    }
}
