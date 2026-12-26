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

import dev.frostlake.executor.expressions.SqlUdfBodyFrame;
import dev.frostlake.metastore.model.Function;
import dev.frostlake.metastore.model.UdfLanguage;

/**
 * The function calls of a column DEFAULT as it fills a row. A default may call no function but a SQL one it expands,
 * which CREATE TABLE judges; a function replaced since by one the default could not have called - a handler's, a
 * block's, or a SQL function that reaches one - is refused where the default calls it.
 */
public final class ColumnDefaultCalls {

    private static final ThreadLocal<Boolean> FILLING = new ThreadLocal<Boolean>();

    private ColumnDefaultCalls() {
    }

    /**
     * Begins filling a column with its default on this thread.
     *
     * @return the state to put back with {@link #end}
     */
    static Boolean begin() {
        final Boolean outer = FILLING.get();
        FILLING.set(Boolean.TRUE);
        return outer;
    }

    /** Puts back what {@link #begin} answered. */
    static void end(final Boolean outer) {
        if (outer == null) {
            FILLING.remove();
        } else {
            FILLING.set(outer);
        }
    }

    /**
     * Refuses a call a default cannot expand; nothing where no default is being filled.
     *
     * @param function the function about to run
     * @param executor the executor running it, or null
     */
    public static void require(final Function function, final QueryExecutor executor) {
        if (FILLING.get() == null) {
            return;
        }
        if (function.getUdfLanguage() != UdfLanguage.SQL || executor != null && function.getBody() != null
                && executor.isProceduralBlock(SqlUdfBodyFrame.executableBody(function.getBody()).trim())) {
            throw new UnexpandableDefaultCall(function.getName());
        }
    }
}
