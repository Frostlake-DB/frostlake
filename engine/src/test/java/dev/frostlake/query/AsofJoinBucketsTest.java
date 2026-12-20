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

import dev.frostlake.BaseDatabaseTest;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An ASOF JOIN finds a left row's closest match among the right rows of its ON keys alone, and answers what the
 * definition does: the greatest (or least) match value that meets the condition among the rows ON keeps.
 */
public class AsofJoinBucketsTest extends BaseDatabaseTest {

    @BeforeEach
    public void createTables() {
        engine.execute("CREATE TABLE l AS SELECT SEQ4() id, IFF(MOD(SEQ4(), 17) = 0, NULL, MOD(SEQ4() * 37, 101)) t, "
            + "IFF(MOD(SEQ4(), 13) = 0, NULL, MOD(SEQ4(), 7)) k FROM TABLE(GENERATOR(ROWCOUNT => 200))");
        engine.execute("CREATE TABLE r AS SELECT SEQ4() id, IFF(MOD(SEQ4(), 19) = 0, NULL, MOD(SEQ4() * 53, 97)) t, "
            + "IFF(MOD(SEQ4(), 11) = 0, NULL, MOD(SEQ4(), 6)) k FROM TABLE(GENERATOR(ROWCOUNT => 150))");
    }

    private String answer(final String sql) {
        return String.valueOf(engine.executeQuery(sql).getRows().get(0).getValue(0));
    }

    private void assertAsDefined(final String match, final String on) {
        final String pick = match.startsWith(">") ? "MAX" : "MIN";
        final String joined = "SELECT l.id, r.t FROM l ASOF JOIN r MATCH_CONDITION(l.t " + match + " r.t)"
            + (on.isEmpty() ? "" : " ON " + on);
        final String defined = "SELECT l.id, " + pick + "(r.t) t FROM l LEFT JOIN r ON l.t " + match + " r.t"
            + (on.isEmpty() ? "" : " AND " + on) + " GROUP BY l.id";
        assertEquals("200", answer("SELECT COUNT(*) FROM (" + joined + ")"));
        assertEquals("0", answer("SELECT COUNT(*) FROM ((" + joined + ") MINUS (" + defined + "))"), joined);
    }

    @ParameterizedTest
    @ValueSource(strings = {">=", ">", "<=", "<"})
    public void theClosestRowIsTheDefinitions(final String match) {
        assertAsDefined(match, "");
        assertAsDefined(match, "l.k = r.k");
        assertAsDefined(match, "l.k = r.k AND MOD(l.id, 2) = MOD(r.id, 2)");
    }

    @ParameterizedTest
    @ValueSource(strings = {"DATEADD(day, %s, '2020-01-01'::DATE)", "DATEADD(hour, %s, '2020-01-01'::TIMESTAMP_NTZ)",
        "DATEADD(hour, %s, '2020-01-01 00:00 +0200'::TIMESTAMP_TZ)", "%s::FLOAT", "LPAD(%s, 4, '0')"})
    public void matchValuesOfEveryKindAreOrdered(final String value) {
        engine.execute("CREATE OR REPLACE TABLE lv AS SELECT id, k, " + String.format(value, "t") + " t FROM l");
        engine.execute("CREATE OR REPLACE TABLE rv AS SELECT id, k, " + String.format(value, "t") + " t FROM r");
        assertEquals("0", answer("SELECT COUNT(*) FROM ((SELECT lv.id, rv.t FROM lv ASOF JOIN rv "
            + "MATCH_CONDITION(lv.t >= rv.t) ON lv.k = rv.k) MINUS (SELECT lv.id, MAX(rv.t) FROM lv LEFT JOIN rv "
            + "ON lv.t >= rv.t AND lv.k = rv.k GROUP BY lv.id))"));
    }

    @Test
    public void theFirstOfEqualRowsIsTaken() {
        engine.execute("CREATE TABLE a (t INT, k INT)");
        engine.execute("INSERT INTO a VALUES (5, 1)");
        engine.execute("CREATE TABLE b (t INT, k INT, n VARCHAR)");
        engine.execute("INSERT INTO b VALUES (9, 1, 'late'), (4, 1, 'first'), (4, 1, 'second'), (9, 1, 'later')");
        assertEquals("first", answer("SELECT b.n FROM a ASOF JOIN b MATCH_CONDITION(a.t >= b.t) ON a.k = b.k"));
        assertEquals("late", answer("SELECT b.n FROM a ASOF JOIN b MATCH_CONDITION(a.t <= b.t) ON a.k = b.k"));
    }
}
