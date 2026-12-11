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
 * The parse trees of the procedure bodies that ran, by their text: a procedure called again, by any session, is read
 * from the tree its body parsed to the first time. Only a body that parsed whole and passed the checks made of it
 * before it runs is kept, with the rewrites made of its tree done, so a kept tree is only read.
 */
final class ProcedureBodyParses {

    private static final BoundedParseCache<FrostlakeParser.SqlScriptContext> KEPT =
        new BoundedParseCache<FrostlakeParser.SqlScriptContext>(512, 16384, 1L << 22);

    private ProcedureBodyParses() {
    }

    /**
     * @param body a procedure's body, as it is parsed
     * @return the tree kept for it, or null
     */
    static FrostlakeParser.SqlScriptContext kept(final String body) {
        return KEPT.get(body);
    }

    /**
     * @param body a procedure's body, as it was parsed
     * @param tree the tree it parsed to, checked and rewritten
     */
    static void keep(final String body, final FrostlakeParser.SqlScriptContext tree) {
        KEPT.put(body, tree);
    }
}
