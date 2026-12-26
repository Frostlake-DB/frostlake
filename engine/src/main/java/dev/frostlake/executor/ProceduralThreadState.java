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
 * What a {@link SQLCommandVisitor} keeps about the blocks and procedures a thread is running: requests of several
 * sessions run beside each other through one visitor, each on its own thread, and a block's variables, its flags
 * and the depth of the procedures it runs in are that request's alone.
 */
final class ProceduralThreadState {

    /** The executor of the thread's blocks and procedures, with their variables, cursors and handlers. */
    ProceduralExecutor executor;

    /**
     * How deep inside an OWNER's-rights stored-procedure body execution currently is. Such a procedure may not
     * change the session it runs in, and the statements that would are refused wherever they appear, inside a
     * BEGIN…END body too. An EXECUTE AS CALLER body never arms this.
     */
    int procedureDepth;

    /** Whether a CALL is being compiled alone, its procedure not run. */
    boolean compilingCall;

    /**
     * How deep inside a SQL stored procedure's body execution currently is, whatever rights the procedure runs
     * with, called by CALL or from a FROM clause.
     */
    int procedureBodyDepth;

    /**
     * The statement the last EXECUTE IMMEDIATE answers for, reached through any EXECUTE IMMEDIATE its text ran in
     * turn; null when the dynamic text held several statements.
     */
    FrostlakeParser.StatementContext dynamicStatement;

    ProceduralThreadState(final QueryExecutor queryExecutor) {
        this.executor = new ProceduralExecutor();
        this.executor.setQueryExecutor(queryExecutor);
    }
}
