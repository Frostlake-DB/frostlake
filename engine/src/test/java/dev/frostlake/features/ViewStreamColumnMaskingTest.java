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

package dev.frostlake.features;

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * A view's own column masking, from its column list or from ALTER VIEW, applies to a stream on the view and to
 * CHANGES over it as it applies where the view is read; the view read AT a stream on it reads it as of the stream's
 * offset, where nothing was written yet (all live-verified).
 */
public class ViewStreamColumnMaskingTest extends MeasuredCellsTestSupport {

    @Test
    public void aMaskedViewsChanges() {
        engine.execute("CREATE OR REPLACE TABLE te751 (id INT, secret VARCHAR) CHANGE_TRACKING = TRUE");
        engine.execute("CREATE OR REPLACE MASKING POLICY mpe751 AS (v VARCHAR) RETURNS VARCHAR -> '***'");
        engine.execute("CREATE OR REPLACE VIEW ve751 (id, secret WITH MASKING POLICY mpe751) CHANGE_TRACKING = TRUE "
            + "AS SELECT id, secret FROM te751");
        engine.execute("CREATE OR REPLACE VIEW vf751 CHANGE_TRACKING = TRUE AS SELECT id, secret FROM te751");
        engine.execute("ALTER VIEW vf751 MODIFY COLUMN secret SET MASKING POLICY mpe751");
        engine.execute("CREATE OR REPLACE STREAM se751 ON VIEW ve751");
        engine.execute("CREATE OR REPLACE STREAM sf751 ON VIEW vf751");
        try {
            Thread.sleep(isLiveSnowflake() ? 2500L : 60L);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        engine.execute("SET e1 = DATE_PART(EPOCH_MILLISECOND, CURRENT_TIMESTAMP())");
        try {
            Thread.sleep(isLiveSnowflake() ? 2500L : 60L);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        engine.execute("INSERT INTO te751 VALUES (1, 'a')");
        try {
            Thread.sleep(isLiveSnowflake() ? 2500L : 60L);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        assertAnswer("1|***", "SELECT id, secret FROM ve751 ORDER BY 1");
        assertAnswer("1|***", "SELECT id, secret FROM vf751 ORDER BY 1");
        assertAnswer("1|***|INSERT", "SELECT id, secret, METADATA$ACTION FROM se751 ORDER BY 1");
        assertAnswer("1|***|INSERT", "SELECT id, secret, METADATA$ACTION FROM sf751 ORDER BY 1");
        assertAnswer("1|***",
            "SELECT id, secret FROM ve751 CHANGES(INFORMATION => DEFAULT) AT(TIMESTAMP => TO_TIMESTAMP_LTZ($e1, 3)) "
                + "ORDER BY 1");
        assertAnswer("1|***",
            "SELECT id, secret FROM vf751 CHANGES(INFORMATION => DEFAULT) AT(TIMESTAMP => TO_TIMESTAMP_LTZ($e1, 3)) "
                + "ORDER BY 1");
        assertAnswer("1|***",
            "SELECT id, secret FROM ve751 CHANGES(INFORMATION => APPEND_ONLY) AT(TIMESTAMP => TO_TIMESTAMP_LTZ($e1, "
                + "3)) ORDER BY 1");
        assertAnswer("", "SELECT id, secret FROM vf751 AT(STREAM => 'sf751') ORDER BY 1");
    }

    @Test
    public void aViewReadAtAStreamFollowsTheOffset() {
        Assumptions.assumeFalse(isLiveSnowflake(), "a read after the stream is consumed was not measured");
        engine.execute("CREATE OR REPLACE TABLE tg751 (id INT) CHANGE_TRACKING = TRUE");
        engine.execute("CREATE OR REPLACE VIEW vg751 CHANGE_TRACKING = TRUE AS SELECT id FROM tg751");
        engine.execute("CREATE OR REPLACE STREAM sg751 ON VIEW vg751");
        engine.execute("CREATE OR REPLACE TABLE ug751 (id INT)");
        engine.execute("INSERT INTO tg751 VALUES (1)");
        assertCells(new String[][] {
            {"SELECT id FROM vg751 AT(STREAM => 'sg751') ORDER BY 1", ""},
            {"INSERT INTO ug751 SELECT id FROM sg751", "1"},
            {"INSERT INTO tg751 VALUES (2)", "1"},
            {"SELECT id FROM vg751 BEFORE(STREAM => 'sg751') ORDER BY 1", "1"},
            {"SELECT id FROM vg751 ORDER BY 1", "1 ;; 2"},
            {"SELECT id FROM vg751 AT(STREAM => 'nosuch751') ORDER BY 1", "REFUSED Stream 'nosuch751' not found."},
            {"SELECT id FROM tg751 AT(STREAM => 'sg751')",
                "REFUSED SQL compilation error: | Unsupported feature 'Time travel AT (STREAM => ...)'."},
        });
    }

    /** An update of a row a join repeats lists its DELETEs together, and a mask over what it changed leaves none. */
    @Test
    public void anUpdateOfARowTheJoinRepeatsIsNoChangeUnderAMask() {
        engine.execute("CREATE TABLE mo (id INT, cid INT, amt INT)");
        engine.execute("CREATE TABLE mc (cid INT, nm VARCHAR)");
        engine.execute("INSERT INTO mc VALUES (1, 'a'), (2, 'b')");
        engine.execute("INSERT INTO mo VALUES (10, 1, 5), (11, 1, 6), (12, 2, 7)");
        engine.execute("CREATE MASKING POLICY stars AS (v VARCHAR) RETURNS VARCHAR -> '***'");
        engine.execute("CREATE VIEW mv (id, nm WITH MASKING POLICY stars, amt) AS SELECT mo.id, mc.nm, mo.amt "
            + "FROM mo JOIN mc ON mo.cid = mc.cid");
        engine.execute("CREATE STREAM mvs ON VIEW mv");
        engine.execute("UPDATE mc SET nm = 'z' WHERE cid = 1");
        engine.execute("UPDATE mc SET nm = 'x' WHERE cid = 2");
        assertEngineAnswer("0", "SELECT COUNT(*) FROM mvs");
        engine.execute("UPDATE mo SET amt = 9 WHERE id = 10");
        assertEngineAnswer("10|***|5|DELETE ;; 10|***|9|INSERT",
            "SELECT id, nm, amt, METADATA$ACTION FROM mvs ORDER BY 4");
    }
}
