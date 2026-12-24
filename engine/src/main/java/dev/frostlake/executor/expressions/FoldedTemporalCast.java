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

package dev.frostlake.executor.expressions;

import java.time.ZoneId;

/**
 * What a cast of a text constant to a date, a time or a timestamp converted to, with what of the session the
 * conversion read: the zone and the flavour a bare TIMESTAMP means. Held by {@link ConstantTemporalCastFold}.
 */
final class FoldedTemporalCast {

    private final Object value;
    private final ZoneId zone;
    private final String timestampMapping;

    /**
     * @param value            the converted value
     * @param zone             the session's zone when it was converted
     * @param timestampMapping the flavour a bare TIMESTAMP meant when it was converted
     */
    FoldedTemporalCast(final Object value, final ZoneId zone, final String timestampMapping) {
        this.value = value;
        this.zone = zone;
        this.timestampMapping = timestampMapping;
    }

    /** @return the converted value */
    Object value() {
        return value;
    }

    /**
     * Whether the session still stands as it did when the value was converted.
     *
     * @param currentZone    the session's zone now
     * @param currentMapping the flavour a bare TIMESTAMP means now
     * @return whether a conversion now would read the same zone and mapping
     */
    boolean convertedUnder(final ZoneId currentZone, final String currentMapping) {
        return zone.equals(currentZone) && timestampMapping.equals(currentMapping);
    }
}
