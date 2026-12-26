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

import dev.frostlake.parser.FrostlakeParser;

/**
 * Tells a request that is one ALTER DYNAMIC TABLE … REFRESH of a table named as written: the one statement that
 * changes a dynamic table's rows and nothing else of the catalog, which a session sends for itself and the
 * scheduler sends for each due table. On an engine whose statements hold the rows of single tables it shares the
 * engine and takes of the data what each of its steps needs (see {@code SharedRefreshHolds}).
 */
public final class LoneRefreshRequest {

    private LoneRefreshRequest() {
    }

    /**
     * Whether a request's text is such a statement. A text that does not parse is none.
     *
     * @param sql the request's text
     * @return true for one ALTER DYNAMIC TABLE name REFRESH
     */
    public static boolean candidate(final String sql) {
        try {
            final FrostlakeParser.SqlScriptContext script = QueryExecutor.parsedScriptQuietly(sql);
            if (script.flowChain().size() != 1 || script.flowChain().get(0).statement().size() != 1) {
                return false;
            }
            final FrostlakeParser.DdlStatementContext ddl = script.flowChain().get(0).statement().get(0).ddlStatement();
            final FrostlakeParser.AlterStatementContext alter = ddl == null ? null : ddl.alterStatement();
            return alter != null && alter.DYNAMIC() != null && alter.objectName() != null
                && alter.dynamicTableAction() != null && alter.dynamicTableAction().REFRESH() != null;
        } catch (final RuntimeException doesNotParse) {
            return false;
        }
    }
}
