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
package dev.frostlake.scripting;

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A SQL statement of a block that answers no rows answers its status line, as it does sent on its own: RESULT_SCAN
 * of its query ID reads that one row, in an anonymous block and in a procedure alike (live-verified answers).
 */
public class BlockStatementResultScanTest extends MeasuredCellsTestSupport {

    private static final String SCAN = "; SELECT $1 INTO :r FROM TABLE(RESULT_SCAN(LAST_QUERY_ID())); RETURN r; END; $$";

    @BeforeEach
    public void table() {
        engine.execute("CREATE OR REPLACE TABLE rs_t (x INT)");
        engine.execute("INSERT INTO rs_t VALUES (1), (2)");
    }

    private static String block(final String statement) {
        return "EXECUTE IMMEDIATE $$ DECLARE r VARCHAR; BEGIN " + statement + SCAN;
    }

    @Test
    public void ddlStatusIsReadBack() {
        assertCells(new String[][] {
            {block("CREATE OR REPLACE TEMPORARY TABLE rs_tmp AS SELECT x FROM rs_t"),
                "Table RS_TMP successfully created."},
            {block("CREATE OR REPLACE TABLE rs_perm AS SELECT x FROM rs_t"), "Table RS_PERM successfully created."},
            {block("CREATE OR REPLACE TABLE rs_plain (y INT)"), "Table RS_PLAIN successfully created."},
            {block("DROP TABLE rs_plain"), "RS_PLAIN successfully dropped."},
            {block("TRUNCATE TABLE rs_perm"), "Statement executed successfully."},
            {block("ALTER TABLE rs_perm ADD COLUMN z INT"), "Statement executed successfully."},
            {block("CREATE OR REPLACE VIEW rs_v AS SELECT x FROM rs_t"), "View RS_V successfully created."},
            {block("CREATE TABLE IF NOT EXISTS rs_perm (q INT)"), "RS_PERM already exists, statement succeeded."},
        });
    }

    @Test
    public void statusIsOneRowOfOneColumn() {
        assertCells(new String[][] {
            {"EXECUTE IMMEDIATE $$ DECLARE r VARCHAR; BEGIN CREATE OR REPLACE TABLE rs_perm2 AS SELECT x FROM rs_t;"
                + " SELECT COUNT(*) || ':' || COUNT(DISTINCT $1) INTO :r FROM TABLE(RESULT_SCAN(LAST_QUERY_ID()));"
                + " RETURN r; END; $$", "1:1"},
            {"EXECUTE IMMEDIATE $$ DECLARE r VARCHAR; BEGIN CREATE OR REPLACE TABLE rs_perm3 AS SELECT x FROM rs_t;"
                + " SELECT OBJECT_CONSTRUCT(*)::VARCHAR INTO :r FROM TABLE(RESULT_SCAN(LAST_QUERY_ID()));"
                + " RETURN r; END; $$", "{\"status\":\"Table RS_PERM3 successfully created.\"}"},
        });
    }

    @Test
    public void procedureStatementStatusIsReadBack() {
        engine.execute("CREATE OR REPLACE PROCEDURE rs_p() RETURNS VARCHAR LANGUAGE SQL AS $$ DECLARE r VARCHAR; BEGIN"
            + " CREATE OR REPLACE TEMPORARY TABLE rs_tmp2 AS SELECT x FROM rs_t" + SCAN);
        assertCells(new String[][] {
            {"CALL rs_p()", "Table RS_TMP2 successfully created."},
        });
    }
}
