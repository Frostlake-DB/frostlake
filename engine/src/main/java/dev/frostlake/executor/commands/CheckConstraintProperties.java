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

package dev.frostlake.executor.commands;

import dev.frostlake.executor.SqlCompilationError;
import dev.frostlake.parser.FrostlakeParser;

import java.util.List;

/**
 * What the properties written after a CHECK constraint come to (live-verified): DISABLE, NOT ENFORCED and DEFERRABLE
 * leave the constraint out, every other property keeps it enforced, and one that enables beside one that disables is
 * refused.
 */
final class CheckConstraintProperties {

    private static final String DEFERRABLE = "DEFERRABLE";

    private Boolean enabled;
    private boolean deferrable;
    private boolean unvalidated;

    private CheckConstraintProperties() {
    }

    /**
     * Judges the properties of one CHECK.
     *
     * @param written the properties, in the order written
     * @return what they come to
     */
    static CheckConstraintProperties read(final List<FrostlakeParser.KeyConstraintPropertyContext> written) {
        final CheckConstraintProperties properties = new CheckConstraintProperties();
        for (final FrostlakeParser.KeyConstraintPropertyContext property : written) {
            if (property.ENFORCED() != null) {
                properties.settle(property.NOT() == null);
            } else if (property.ENABLE() != null || property.DISABLE() != null) {
                properties.settle(property.ENABLE() != null);
                properties.unvalidated = properties.unvalidated
                    || property.keyValidation() != null && property.keyValidation().NOVALIDATE() != null;
            } else if (property.NOT() == null && property.identifier() != null
                    && DEFERRABLE.equalsIgnoreCase(property.identifier().getText())) {
                properties.deferrable = true;
            }
        }
        return properties;
    }

    /** Whether the table keeps the constraint and holds its rows to it. */
    boolean kept() {
        return !deferrable && !Boolean.FALSE.equals(enabled);
    }

    /** Whether NOVALIDATE leaves the rows the table already holds unread. */
    boolean unvalidated() {
        return unvalidated;
    }

    private void settle(final boolean now) {
        if (enabled != null && enabled.booleanValue() != now) {
            throw new RuntimeException(SqlCompilationError.of("Conflicting constraint properties"));
        }
        enabled = Boolean.valueOf(now);
    }
}
