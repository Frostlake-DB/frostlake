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
package dev.frostlake.executor;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.metastore.DatabaseReader;
import dev.frostlake.metastore.DatabaseReads;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a statement may reach is judged by the bodies its names stand for, and a request shares every database that
 * holds one of those bodies or is named by one, so that none of them changes before the request reads it.
 */
public class ReachedDatabasesSharedTest {

    private DatabaseEngine engine;
    private final Set<String> shared = new HashSet<String>();
    private Runnable onFirstShare;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        for (final String database : new String[] {"x", "y", "z", "other"}) {
            engine.execute("CREATE DATABASE " + database);
        }
        engine.execute("CREATE TABLE z.PUBLIC.t (k INT)");
        engine.execute("CREATE VIEW x.PUBLIC.v AS SELECT * FROM z.PUBLIC.t");
        engine.execute("CREATE VIEW y.PUBLIC.rv AS SELECT * FROM x.PUBLIC.v");
        engine.execute("CREATE VIEW other.PUBLIC.unread AS SELECT 1 a");
        engine.execute("CREATE PROCEDURE z.PUBLIC.p() RETURNS INT AS BEGIN DROP TABLE z.PUBLIC.t; RETURN 1; END");
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private static String folded(final String database) {
        return database.toUpperCase(Locale.ROOT);
    }

    private boolean writes(final String sql) {
        final DatabaseReader displaced = DatabaseReads.bind(new DatabaseReader() {
            @Override
            public void reading(final String database) {
                if (shared.add(folded(database)) && shared.contains("X") && onFirstShare != null) {
                    final Runnable once = onFirstShare;
                    onFirstShare = null;
                    once.run();
                }
            }

            @Override
            public boolean holds(final String database) {
                return shared.contains(folded(database));
            }
        });
        // As a request shares the session's current database and the named ones before it is judged.
        DatabaseLocalStatements.readNamed(sql, "Y");
        try {
            return ReadOnlyBodies.reachWrite(engine.getCatalog(), sql, null);
        } finally {
            DatabaseReads.restore(displaced);
        }
    }

    @Test
    public void theDatabasesOfEveryBodyReachedAreShared() {
        assertFalse(writes("SELECT * FROM rv"));
        assertEquals(new HashSet<String>(Arrays.asList("X", "Y", "Z")), shared);
    }

    @Test
    public void aBodyOfTheSameNameInAnotherDatabaseIsNotFollowed() {
        assertFalse(writes("SELECT * FROM unread"));
        assertEquals(Collections.singleton("Y"), shared);
    }

    @Test
    public void aNameInAStringIsFollowed() {
        assertFalse(writes("SELECT * FROM IDENTIFIER('other.public.unread')"));
        assertEquals(new HashSet<String>(Arrays.asList("OTHER", "Y")), shared);
    }

    @Test
    public void aBodyReplacedBeforeItsDatabaseWasSharedIsJudgedAsItIsNow() {
        onFirstShare = new Runnable() {
            @Override
            public void run() {
                engine.execute("CREATE OR REPLACE VIEW x.PUBLIC.v AS SELECT * FROM TABLE(TO_QUERY('CALL z.PUBLIC.p()'))");
            }
        };
        assertTrue(writes("SELECT * FROM rv"));
    }
}
