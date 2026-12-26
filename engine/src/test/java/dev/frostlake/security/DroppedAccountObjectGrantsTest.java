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

import dev.frostlake.DatabaseEngine;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A privilege granted on an account-level object goes with the object when it is dropped: an object that takes the
 * name later is another object, and starts with its owner's OWNERSHIP alone, as a new table does under a dropped
 * table's name. Engine only: the live account allows no CREATE ROLE or GRANT.
 */
public class DroppedAccountObjectGrantsTest {

    private static final String LOCATIONS = " STORAGE_LOCATIONS = ((NAME = 'loc1' STORAGE_PROVIDER = 'S3'"
        + " STORAGE_BASE_URL = 's3://b/p/' STORAGE_AWS_ROLE_ARN = 'arn:aws:iam::001234567890:role/r'))";

    private DatabaseEngine engine;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        engine.execute("CREATE ROLE dg_r");
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    /** The privileges SHOW GRANTS TO ROLE dg_r lists on a kind of object, sorted. */
    private String held(final String kind) {
        final List<String> out = new ArrayList<>();
        for (final Row row : engine.executeQuery("SHOW GRANTS TO ROLE dg_r").getRows()) {
            if (kind.equals(String.valueOf(row.getValue(2)))) {
                out.add(row.getValue(1) + " ON " + row.getValue(3));
            }
        }
        Collections.sort(out);
        return String.join(",", out);
    }

    /**
     * Grants on an object, drops it and creates one of its name: the grants are listed until the drop alone. So with
     * CREATE OR REPLACE, for a kind that takes it.
     */
    private void droppedAndCreatedAgain(final String kind, final String granted, final String create,
                                        final String grant, final String drop, final boolean replaces) {
        engine.execute(create);
        engine.execute(grant);
        assertEquals(granted, held(kind), "granted on the first object");
        engine.execute(drop);
        assertEquals("", held(kind), "nothing is granted on a dropped object");
        engine.execute(create);
        assertEquals("", held(kind), "nothing is granted on the object that took the name");
        if (!replaces) {
            return;
        }
        engine.execute(grant);
        assertEquals(granted, held(kind));
        engine.execute(create.replaceFirst("^CREATE ", "CREATE OR REPLACE "));
        assertEquals("", held(kind), "nothing is granted on the object that replaced it");
    }

    @Test
    public void aWarehouseThatTakesADroppedOnesNameHasNoneOfItsGrants() {
        droppedAndCreatedAgain("WAREHOUSE", "OPERATE ON DG_W,USAGE ON DG_W", "CREATE WAREHOUSE dg_w",
            "GRANT USAGE, OPERATE ON WAREHOUSE dg_w TO ROLE dg_r", "DROP WAREHOUSE dg_w", true);
    }

    @Test
    public void anExternalVolumeThatTakesADroppedOnesNameHasNoneOfItsGrants() {
        droppedAndCreatedAgain("EXTERNAL_VOLUME", "USAGE ON DG_V", "CREATE EXTERNAL VOLUME dg_v" + LOCATIONS,
            "GRANT USAGE ON EXTERNAL VOLUME dg_v TO ROLE dg_r", "DROP EXTERNAL VOLUME dg_v", true);
    }

    @Test
    public void aUserThatTakesADroppedOnesNameHasNoneOfItsGrants() {
        droppedAndCreatedAgain("USER", "MONITOR ON DG_U", "CREATE USER dg_u",
            "GRANT MONITOR ON USER dg_u TO ROLE dg_r", "DROP USER dg_u", true);
    }

    @Test
    public void aComputePoolThatTakesADroppedOnesNameHasNoneOfItsGrants() {
        droppedAndCreatedAgain("COMPUTE_POOL", "USAGE ON DG_P",
            "CREATE COMPUTE POOL dg_p MIN_NODES = 1 MAX_NODES = 1 INSTANCE_FAMILY = CPU_X64_XS",
            "GRANT USAGE ON COMPUTE POOL dg_p TO ROLE dg_r", "DROP COMPUTE POOL dg_p", false);
    }

    /** A warehouse of a quoted name in another case is another warehouse: its grants stay. */
    @Test
    public void aWarehouseOfAnotherCaseKeepsItsGrants() {
        engine.execute("CREATE WAREHOUSE \"dg_w\"");
        engine.execute("GRANT USAGE ON WAREHOUSE \"dg_w\" TO ROLE dg_r");
        engine.execute("CREATE WAREHOUSE dg_w");
        engine.execute("DROP WAREHOUSE dg_w");
        engine.execute("CREATE WAREHOUSE dg_w");
        assertEquals("USAGE ON \"dg_w\"", held("WAREHOUSE"));
    }

    /** The grants of a dropped external volume wait for its UNDROP. */
    @Test
    public void anUndroppedExternalVolumeHasItsGrantsAgain() {
        engine.execute("CREATE EXTERNAL VOLUME dg_v" + LOCATIONS);
        engine.execute("GRANT USAGE ON EXTERNAL VOLUME dg_v TO ROLE dg_r");
        engine.execute("DROP EXTERNAL VOLUME dg_v");
        assertEquals("", held("EXTERNAL_VOLUME"));
        engine.execute("UNDROP EXTERNAL VOLUME dg_v");
        assertEquals("USAGE ON DG_V", held("EXTERNAL_VOLUME"));
    }
}
