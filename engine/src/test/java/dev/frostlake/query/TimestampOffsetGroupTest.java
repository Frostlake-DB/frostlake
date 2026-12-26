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

package dev.frostlake.query;

import org.junit.jupiter.api.Test;

/**
 * Equal instants written at several offsets are one group, reported at the smallest offset whichever row came first.
 */
public class TimestampOffsetGroupTest extends MeasuredCellsTestSupport {

    @Test
    public void eitherOrder() {
        engine.execute("CREATE TABLE z (x TIMESTAMP_TZ)");
        engine.execute("INSERT INTO z VALUES ('2024-01-04 10:00 +01:00'), ('2024-01-04 09:00 +00:00')");
        engine.execute("CREATE TABLE y (x TIMESTAMP_TZ)");
        engine.execute("INSERT INTO y VALUES ('2024-01-04 09:00 +00:00'), ('2024-01-04 10:00 +01:00')");
        assertAnswer("2024-01-04T09:00Z|2",
            "SELECT x, COUNT(*) FROM z GROUP BY x");
        assertAnswer("2024-01-04T09:00Z|2",
            "SELECT x, COUNT(*) FROM y GROUP BY x");
        assertAnswer("09:00 Z|2",
            "SELECT TO_CHAR(x, 'HH24:MI TZH:TZM'), COUNT(*) FROM z GROUP BY x");
        assertAnswer("09:00 Z|2",
            "SELECT TO_CHAR(x, 'HH24:MI TZH:TZM'), COUNT(*) FROM y GROUP BY x");
        assertEngineAnswer("09:00 Z|2",
            "SELECT TO_CHAR(k, 'HH24:MI TZH:TZM'), c FROM (SELECT x AS k, COUNT(*) AS c FROM z GROUP BY ALL)");
        assertEngineAnswer("10:00 +01:00|2",
            "SELECT TO_CHAR(MAX(x), 'HH24:MI TZH:TZM'), COUNT(*) FROM z GROUP BY DATE_TRUNC('HOUR', x)");
        assertAnswer("2024-01-04 09:00:00.000 Z|2",
            "SELECT x::TEXT, COUNT(*) FROM z GROUP BY x");
        assertAnswer("2024-01-04T09:00Z",
            "SELECT DISTINCT x FROM z");
        assertAnswer("2024-01-04T09:00Z",
            "SELECT DISTINCT x FROM y");
    }

    @Test
    public void threeOffsets() {
        engine.execute("CREATE TABLE w (x TIMESTAMP_TZ, n NUMBER(4,1))");
        engine.execute("INSERT INTO w VALUES ('2024-01-04 10:00 +01:00', 1), ('2024-01-04 04:00 -05:00', 1), "
            + "('2024-01-04 09:00 +00:00', 1)");
        assertAnswer("2024-01-04T04:00-05:00|3",
            "SELECT x, COUNT(*) FROM w GROUP BY x");
        assertAnswer("2024-01-04T04:00-05:00",
            "SELECT DISTINCT x FROM w");
        assertAnswer("2024-01-04T04:00-05:00|2024-01-04T10:00+01:00",
            "SELECT MIN(x), MAX(x) FROM w");
        assertEngineAnswer("1.0|2024-01-04T04:00-05:00|2024-01-04T10:00+01:00",
            "SELECT n, MIN(x), MAX(x) FROM w GROUP BY n");
        assertEngineAnswer("1.0|2024-01-04T04:00-05:00",
            "SELECT DISTINCT n, x FROM w");
        assertEngineAnswer("2024-01-04T10:00+01:00|2024-01-04T04:00-05:00",
            "SELECT LEAST('2024-01-04 10:00 +01:00'::TIMESTAMP_TZ, '2024-01-04 04:00 -05:00'::TIMESTAMP_TZ), "
            + "GREATEST('2024-01-04 04:00 -05:00'::TIMESTAMP_TZ, '2024-01-04 10:00 +01:00'::TIMESTAMP_TZ)");
    }
}
