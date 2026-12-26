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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * UNDROP SCHEMA of a name a schema holds is refused as an object that already exists, before any dropped version is
 * looked for, and a dropped one stays for a later UNDROP; a guarded ALTER MODEL looks for the tags it sets before the
 * model (live-verified).
 */
public class UndropExistingSchemaTest extends BaseDatabaseTest {

    private String refusal(final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        }).getMessage();
    }

    @Test
    public void undropOverAnExistingSchemaIsRefused() {
        engine.execute("CREATE SCHEMA s3");
        engine.execute("CREATE TABLE s3.kept (n INT)");
        engine.execute("DROP SCHEMA s3");
        engine.execute("CREATE SCHEMA s3");
        assertEquals("SQL compilation error:\nObject 'S3' already exists.", refusal("UNDROP SCHEMA s3"));
        engine.execute("CREATE SCHEMA s4");
        assertEquals("SQL compilation error:\nObject 'S4' already exists.", refusal("UNDROP SCHEMA s4"));
        // The dropped version stays: once the name is free it comes back.
        engine.execute("ALTER SCHEMA s3 RENAME TO s3b");
        engine.execute("UNDROP SCHEMA s3");
        assertEquals(0L, ((Number) engine.execute("SELECT COUNT(*) FROM s3.kept").getResultSets().get(0).getRows()
            .get(0).getValues().get(0)).longValue());
    }

    @Test
    public void aGuardedAlterModelLooksForItsTags() {
        final String refused = refusal("ALTER MODEL IF EXISTS m SET TAG t = 'v'");
        assertTrue(refused.startsWith("SQL compilation error:\nTag 'T' does not exist or not authorized."), refused);
        engine.execute("CREATE TAG t");
        engine.execute("ALTER MODEL IF EXISTS m SET TAG t = 'v'");
    }
}
