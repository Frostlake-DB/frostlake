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

import org.antlr.v4.runtime.ParserRuleContext;

import java.util.List;

/** A relation an alias column list renames the columns of (see {@link AliasListReferences}). */
final class AliasListedRelation {

    private final String key;
    private final List<String> listed;
    private final ParserRuleContext source;
    /** The names the columns have in the source, or null where they are not known. */
    private List<String> names;
    private boolean read;

    /**
     * @param key    the alias, canonical
     * @param listed the names its list gives, canonical, in order
     * @param source what it is an alias of
     */
    AliasListedRelation(final String key, final List<String> listed, final ParserRuleContext source) {
        this.key = key;
        this.listed = listed;
        this.source = source;
    }

    String getKey() {
        return key;
    }

    List<String> getListed() {
        return listed;
    }

    ParserRuleContext getSource() {
        return source;
    }

    List<String> getNames() {
        return names;
    }

    /** Keeps the source's names, null where they are not known. */
    void setNames(final List<String> sourceNames) {
        this.names = sourceNames;
        this.read = true;
    }

    /** Whether the source's names were asked for already. */
    boolean isRead() {
        return read;
    }
}
