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

import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A tag carrying a masking policy masks a view's columns as it masks a table's (documented): set on the column, on the
 * view, on its schema or on its database. The table's policy applies first and the view's to its answers; a policy
 * attached to the view's column wins over a tag's.
 */
public class TagMaskedViewColumnTest extends MeasuredCellsTestSupport {

    @BeforeEach
    public void seed() {
        engine.execute("CREATE TABLE t (k INT, v INT, s VARCHAR)");
        engine.execute("INSERT INTO t VALUES (1, 7, 'a'), (2, 8, 'b')");
        engine.execute("CREATE MASKING POLICY more AS (x INT) RETURNS INT -> x + 1000");
        engine.execute("CREATE TAG tg");
        engine.execute("ALTER TAG tg SET MASKING POLICY more");
        engine.execute("CREATE VIEW w AS SELECT * FROM t");
    }

    @Test
    public void theColumnAndTheViewAreMaskedByTheirTags() {
        engine.execute("ALTER VIEW w MODIFY COLUMN v SET TAG tg = 'x'");
        assertCells(new String[][] {
            {"SELECT * FROM w ORDER BY k", "1|1007|a ;; 2|1008|b", ENGINE_ONLY},
            {"SELECT a.v FROM w a WHERE a.v > 100 ORDER BY 1 LIMIT 1", "1007", ENGINE_ONLY},
            {"SELECT * FROM (SELECT v j FROM w) ORDER BY j", "1007 ;; 1008", ENGINE_ONLY},
            {"SELECT * FROM t ORDER BY k", "1|7|a ;; 2|8|b"},
            {"SELECT policy_name, ref_column_name, tag_name, policy_status FROM TABLE(INFORMATION_SCHEMA.POLICY_REFERENCES("
                + "REF_ENTITY_NAME => 'w', REF_ENTITY_DOMAIN => 'view'))", "MORE|V|TG|ACTIVE", ENGINE_ONLY},
        });
        engine.execute("ALTER VIEW w MODIFY COLUMN v UNSET TAG tg");
        assertAnswer("1|7|a ;; 2|8|b", "SELECT * FROM w ORDER BY k");
        engine.execute("ALTER VIEW w SET TAG tg = 'x'");
        assertEngineAnswer("1001|1007|a ;; 1002|1008|b", "SELECT * FROM w ORDER BY k");
    }

    @Test
    public void theTablesPolicyAppliesFirst() {
        engine.execute("CREATE MASKING POLICY twice AS (x INT) RETURNS INT -> x * 2");
        engine.execute("ALTER TABLE t MODIFY COLUMN v SET MASKING POLICY twice");
        engine.execute("ALTER VIEW w MODIFY COLUMN v SET TAG tg = 'x'");
        assertEngineAnswer("1014 ;; 1016", "SELECT v FROM w ORDER BY 1");
        engine.execute("CREATE VIEW ww AS SELECT v FROM w");
        engine.execute("ALTER VIEW ww MODIFY COLUMN v SET MASKING POLICY twice");
        assertEngineAnswer("2028 ;; 2032", "SELECT v FROM ww ORDER BY 1");
    }

    @Test
    public void aPolicyOfTheColumnWinsAndTwoTagsRefuse() {
        engine.execute("CREATE MASKING POLICY own AS (x INT) RETURNS INT -> -1");
        engine.execute("ALTER VIEW w SET TAG tg = 'x'");
        engine.execute("ALTER VIEW w MODIFY COLUMN v SET MASKING POLICY own");
        assertEngineAnswer("1001|-1|a ;; 1002|-1|b", "SELECT * FROM w ORDER BY k");
        engine.execute("CREATE TAG tg2");
        engine.execute("ALTER TAG tg2 SET MASKING POLICY own");
        engine.execute("ALTER VIEW w MODIFY COLUMN k SET TAG tg2 = 'x'");
        assertEngineAnswer("REFUSED SQL execution error: Column TEST_DB.TEST_SCHEMA.W.K is mapped to multiple masking"
            + " policies by tags.Please contact your local administrator to fix the issue.", "SELECT k FROM w");
        assertEngineAnswer("a ;; b", "SELECT s FROM w ORDER BY 1");
    }

    @Test
    public void aConditionalPolicyReadsTheViewsColumns() {
        engine.execute("CREATE MASKING POLICY byk AS (x VARCHAR, k INT) RETURNS VARCHAR -> IFF(k = 1, '*', x)");
        engine.execute("CREATE TAG tc");
        engine.execute("ALTER TAG tc SET MASKING POLICY byk");
        engine.execute("ALTER VIEW w MODIFY COLUMN s SET TAG tc = 'x'");
        assertEngineAnswer("1|* ;; 2|b", "SELECT k, s FROM w ORDER BY k");
        engine.execute("CREATE VIEW nok AS SELECT v, s FROM t");
        engine.execute("ALTER VIEW nok MODIFY COLUMN s SET TAG tc = 'x'");
        assertEngineAnswer("REFUSED SQL execution error: Column TEST_DB.TEST_SCHEMA.NOK.S is mapped to a masking policy"
            + " where the table doesn't have a column for a secondary argument name of the policy.Please contact your"
            + " local administrator to fix the issue.", "SELECT s FROM nok");
        assertEngineAnswer("7 ;; 8", "SELECT v FROM nok ORDER BY 1");
    }

    @Test
    public void aPolicyReadsTheTagOfTheViewsColumn() {
        engine.execute("CREATE TAG tl");
        engine.execute("CREATE MASKING POLICY level AS (x VARCHAR) RETURNS VARCHAR ->"
            + " SYSTEM$GET_TAG_ON_CURRENT_COLUMN('tl') || '/' || x");
        engine.execute("ALTER TAG tl SET MASKING POLICY level");
        engine.execute("ALTER VIEW w MODIFY COLUMN s SET TAG tl = 'high'");
        assertEngineAnswer("high/a ;; high/b", "SELECT q.s FROM w q ORDER BY 1");
    }

    @Test
    public void aStreamAndAnUnloadReadThroughTheTagsPolicy() {
        engine.execute("ALTER TABLE t SET CHANGE_TRACKING = TRUE");
        engine.execute("CREATE STREAM st ON VIEW w");
        engine.execute("ALTER VIEW w SET TAG tg = 'x'");
        engine.execute("INSERT INTO t VALUES (3, 9, 'c')");
        assertEngineAnswer("1003|1009|c|INSERT", "SELECT k, v, s, METADATA$ACTION FROM st");
        engine.execute("ALTER VIEW w UNSET TAG tg");
        engine.execute("ALTER TABLE t MODIFY COLUMN v SET TAG tg = 'x'");
        engine.execute("CREATE STAGE out_stage");
        engine.execute("COPY INTO @out_stage/f FROM t FILE_FORMAT = (TYPE = CSV COMPRESSION = NONE) SINGLE = TRUE");
        assertEngineAnswer("1007 ;; 1008 ;; 1009", "SELECT $2 FROM @out_stage/f ORDER BY 1");
    }
}
