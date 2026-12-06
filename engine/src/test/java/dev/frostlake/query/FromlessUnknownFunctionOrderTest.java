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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A FROM-less query's unknown function outranks an earlier item's call refused for its argument count, and the
 * session's own CALL refuses an argument's undeclared name before the procedure's name or arity (live-verified).
 */
public class FromlessUnknownFunctionOrderTest extends BaseDatabaseTest {

    private String refusal(final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery(sql);
            }
        }).getMessage();
    }

    @Test
    public void aLaterUnknownFunctionSpeaksFirst() {
        assertEquals("SQL compilation error:\nUnknown function NOSUCHFN.", refusal("SELECT LOG(1), NOSUCHFN(1)"));
        assertEquals("SQL compilation error:\nUnknown function NOSUCHFN.", refusal("SELECT DIV(1), NOSUCHFN(1)"));
    }

    @Test
    public void aCallsArgumentNameIsJudgedFirst() {
        engine.execute("CREATE PROCEDURE p1() RETURNS INT LANGUAGE SQL AS 'BEGIN RETURN 1; END'");
        assertEquals("SQL compilation error: error line 1 at position 16\ninvalid identifier 'NOSUCHCOL'",
            refusal("CALL nosuchproc(nosuchcol)"));
        assertEquals("SQL compilation error: error line 1 at position 11\ninvalid identifier 'NOSUCHCOL'",
            refusal("CALL p1(1, nosuchcol)"));
        assertEquals(1L, ((Number) engine.executeQuery("CALL p1()").getRows().get(0).getValues().get(0)).longValue());
    }
}
