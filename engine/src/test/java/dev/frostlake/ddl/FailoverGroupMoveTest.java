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

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** ALTER FAILOVER GROUP … MOVE of databases and shares, and DROP MANAGED ACCOUNT IF EXISTS. */
public class FailoverGroupMoveTest extends MeasuredCellsTestSupport {

    private static final String REFUSED = "REFUSED SQL compilation error: | ";

    @BeforeEach
    public void groups() {
        Assumptions.assumeFalse(isLiveSnowflake(), "the account's failover groups are not altered");
        engine.execute("USE ROLE ACCOUNTADMIN");
        engine.execute("CREATE SHARE mv_s");
        engine.execute("CREATE FAILOVER GROUP mv_a OBJECT_TYPES = DATABASES, SHARES ALLOWED_DATABASES = test_db"
            + " ALLOWED_SHARES = mv_s ALLOWED_ACCOUNTS = myorg.other");
        engine.execute("CREATE FAILOVER GROUP mv_b OBJECT_TYPES = DATABASES ALLOWED_ACCOUNTS = myorg.other");
    }

    private static String listed(final String kind, final String group) {
        return "SHOW " + kind + " IN FAILOVER GROUP " + group + " ->> SELECT \"name\" FROM $1";
    }

    @Test
    public void aDatabaseMovesFromOneGroupToAnother() {
        assertAnswer("Statement executed successfully.",
            "ALTER FAILOVER GROUP mv_a MOVE DATABASES test_db TO FAILOVER GROUP mv_b");
        assertEngineAnswer("", listed("DATABASES", "mv_a"));
        assertEngineAnswer("TEST_DB", listed("DATABASES", "mv_b"));
        assertEngineAnswer(REFUSED + "Failover group MV_A does not include TEST_DB in its ALLOWED_DATABASES.",
            "ALTER FAILOVER GROUP mv_a MOVE DATABASES test_db TO FAILOVER GROUP mv_b");
    }

    @Test
    public void theTargetGroupListsTheKind() {
        assertEngineAnswer(REFUSED + "Failover group MV_B does not include SHARES in its OBJECT_TYPES.",
            "ALTER FAILOVER GROUP mv_a MOVE SHARES mv_s TO FAILOVER GROUP mv_b");
        assertEngineAnswer("1", "SHOW SHARES IN FAILOVER GROUP mv_a ->> SELECT COUNT(*) FROM $1");
        assertAnswer(REFUSED + "syntax error line 1 at position 26 unexpected 'SHIFT'.",
            "ALTER FAILOVER GROUP mv_a SHIFT SHARES mv_s TO FAILOVER GROUP mv_b");
    }

    @Test
    public void aManagedAccountThatIsNotThereIsPassedOver() {
        assertEngineAnswer("Drop statement executed successfully (NO_ACC already dropped).",
            "DROP MANAGED ACCOUNT IF EXISTS no_acc");
    }
}
