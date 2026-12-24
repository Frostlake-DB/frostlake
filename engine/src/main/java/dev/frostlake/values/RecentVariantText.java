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

package dev.frostlake.values;

/** A semi-structured value with the canonical text made for it, as {@link RecentVariantTexts} remembers the pair. */
final class RecentVariantText {

    private final VariantValue value;
    private final String text;

    RecentVariantText(final VariantValue value, final String text) {
        this.value = value;
        this.text = text;
    }

    VariantValue value() {
        return value;
    }

    String text() {
        return text;
    }
}
