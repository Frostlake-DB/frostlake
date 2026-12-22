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

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** What an AGGREGATION POLICY allows: which functions keep a row from being told, and what a body's verdict says. */
public final class AggregationPolicyRules {

    /** The aggregates that tell of a group as a whole; every other one can hand back a single row's own value. */
    private static final Set<String> ALLOWED = new HashSet<>(Arrays.asList(
        "COUNT", "SUM", "AVG", "STDDEV", "STDDEV_SAMP", "STDDEV_POP", "APPROX_COUNT_DISTINCT", "HLL",
        "HLL_ACCUMULATE"));

    /** The functions that may stand around a group's key beside an aggregate. */
    private static final Set<String> KEY_KEEPING = new HashSet<>(Arrays.asList(
        "CONCAT", "CONCAT_WS", "UPPER", "LOWER", "TRIM", "ROUND"));

    private AggregationPolicyRules() {
    }

    /**
     * Whether an aggregate may be read under an aggregation policy.
     *
     * @param name     the aggregate, upper-cased
     * @param distinct whether it is called over DISTINCT values, which COUNT alone may be
     * @return true where it may
     */
    static boolean allows(final String name, final boolean distinct) {
        return ALLOWED.contains(name) && (!distinct || "COUNT".equals(name));
    }

    /** Whether a function may stand around a group's key beside an aggregate. */
    static boolean keepsKey(final String name) {
        return KEY_KEEPING.contains(name);
    }

    /**
     * The minimum group size a body's verdict carries: AGGREGATION_CONSTRAINT's, which may be 0, or -1 for a verdict
     * that constrains nothing.
     */
    public static int minGroupSize(final String verdict) {
        if (verdict == null) {
            return -1;
        }
        final int key = verdict.indexOf("\"min_group_size\":");
        if (key < 0) {
            return -1;
        }
        final StringBuilder digits = new StringBuilder();
        for (int i = key + "\"min_group_size\":".length(); i < verdict.length(); i++) {
            final char c = verdict.charAt(i);
            if (c >= '0' && c <= '9') {
                digits.append(c);
            } else if (digits.length() > 0) {
                break;
            }
        }
        return digits.length() == 0 ? -1 : Integer.parseInt(digits.toString());
    }
}
