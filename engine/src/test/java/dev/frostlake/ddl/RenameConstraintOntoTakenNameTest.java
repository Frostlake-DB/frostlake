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
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * ALTER TABLE … RENAME CONSTRAINT refuses a name another constraint of the table carries - a unique key's, the
 * primary key's, a foreign key's or a check's - and renames nothing. The sentence is any object's,
 * {@code Object 'K' already exists.}, where ADD CONSTRAINT under a taken name answers its own for every constraint
 * but a foreign key. The cells over a foreign key run on the embedded engine.
 */
public class RenameConstraintOntoTakenNameTest extends BaseDatabaseTest {

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE rp (id INT PRIMARY KEY)");
        engine.execute("CREATE TABLE rc (a INT, b INT, c INT CONSTRAINT uc UNIQUE, d INT, CONSTRAINT pk PRIMARY KEY (d),"
            + " CONSTRAINT k1 UNIQUE (a), CONSTRAINT k2 UNIQUE (b), CONSTRAINT fk FOREIGN KEY (a) REFERENCES rp (id),"
            + " CONSTRAINT ck CHECK (a > 0))");
    }

    private static String taken(final String name) {
        return "SQL compilation error:\nObject '" + name + "' already exists.";
    }

    private String refusalOf(final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        }, sql).getMessage();
    }

    /** The table's key constraints by name, sorted. */
    private List<String> keys() {
        final List<String> names = new ArrayList<>();
        for (final String listing : new String[] {"SHOW UNIQUE KEYS IN TABLE rc", "SHOW PRIMARY KEYS IN TABLE rc",
            "SHOW IMPORTED KEYS IN TABLE rc"}) {
            final ResultSet listed = engine.executeQuery(listing);
            final int column = listed.getColumnIndex(listing.contains("IMPORTED") ? "fk_name" : "constraint_name");
            for (final Row row : listed.getRows()) {
                names.add(String.valueOf(row.getValue(column)));
            }
        }
        Collections.sort(names);
        return names;
    }

    @Test
    public void aUniqueKeyIsNotRenamedOntoAnotherUniqueKeysName() {
        assertEquals(taken("K2"), refusalOf("ALTER TABLE rc RENAME CONSTRAINT k1 TO k2"));
        // ADD CONSTRAINT under the taken name keeps its own sentence.
        assertEquals("SQL compilation error:\nconstraint 'K2' already exists for table 'RC'",
            refusalOf("ALTER TABLE rc ADD CONSTRAINT k2 UNIQUE (c)"));
    }

    @Test
    public void aPrimaryKeysAUniqueKeysOrAChecksNameIsRefused() {
        assertEquals(taken("PK"), refusalOf("ALTER TABLE rc RENAME CONSTRAINT k1 TO pk"));
        assertEquals(taken("K1"), refusalOf("ALTER TABLE rc RENAME CONSTRAINT pk TO k1"));
        assertEquals(taken("UC"), refusalOf("ALTER TABLE rc RENAME CONSTRAINT pk TO uc"));
        assertEquals(taken("CK"), refusalOf("ALTER TABLE rc RENAME CONSTRAINT k1 TO ck"));
        assertEquals(taken("CK"), refusalOf("ALTER TABLE rc RENAME CONSTRAINT k2 TO ck"));
        final List<String> unchanged = new ArrayList<>();
        Collections.addAll(unchanged, "FK", "K1", "K2", "PK", "UC");
        assertEquals(unchanged, keys());
    }

    @Test
    public void aForeignKeysNameIsRefused() {
        Assumptions.assumeFalse(isLiveSnowflake(), "the cells over a foreign key are the engine's");
        assertEquals(taken("FK"), refusalOf("ALTER TABLE rc RENAME CONSTRAINT uc TO fk"));
        assertEquals(taken("K1"), refusalOf("ALTER TABLE rc RENAME CONSTRAINT fk TO k1"));
        // A foreign key added under a taken name is worded alike.
        assertEquals(taken("FK"), refusalOf("ALTER TABLE rc ADD CONSTRAINT fk FOREIGN KEY (b) REFERENCES rp (id)"));
        final List<String> unchanged = new ArrayList<>();
        Collections.addAll(unchanged, "FK", "K1", "K2", "PK", "UC");
        assertEquals(unchanged, keys());
    }

    @Test
    public void aConstraintThatIsNotThereIsMissedFirst() {
        assertEquals("SQL compilation error:\nconstraint 'NOSUCH' does not exist",
            refusalOf("ALTER TABLE rc RENAME CONSTRAINT nosuch TO k2"));
    }

    @Test
    public void aFreeNameAndTheConstraintsOwnNameAreTaken() {
        engine.execute("ALTER TABLE rc RENAME CONSTRAINT k1 TO k1");
        engine.execute("ALTER TABLE rc RENAME CONSTRAINT k1 TO k3");
        // The name the constraint left is free again.
        engine.execute("ALTER TABLE rc RENAME CONSTRAINT k2 TO k1");
        final List<String> renamed = new ArrayList<>();
        Collections.addAll(renamed, "FK", "K1", "K3", "PK", "UC");
        assertEquals(renamed, keys());
    }
}
