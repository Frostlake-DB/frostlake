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

package dev.frostlake.ddl;

import dev.frostlake.BaseDatabaseTest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * CREATE SCHEMA's clause edges: a COMMENT of no text is an invalid value of the parameter; a comma after the tag
 * clause is refused at the comma; WITH MANAGED ACCESS after a comma is refused at its WITH and again at its ACCESS
 * (live-verified).
 */
public class CreateSchemaClauseEdgesTest extends BaseDatabaseTest {

    private String refusal(final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        }).getMessage();
    }

    @Test
    public void aCommentOfNoTextIsAnInvalidValue() {
        assertEquals("SQL compilation error:\ninvalid value [TRUE] for parameter 'COMMENT'",
            refusal("CREATE SCHEMA r12 COMMENT=TRUE"));
    }

    @Test
    public void commasWhereTheAccountReadsNone() {
        engine.execute("CREATE TAG tg2");
        assertEquals("SQL compilation error:\nsyntax error line 1 at position 39 unexpected ','.",
            refusal("CREATE SCHEMA r6f TAG (PUBLIC.tg2='a') ,"));
        assertEquals("SQL compilation error:\nsyntax error line 1 at position 32 unexpected 'WITH'.\n"
            + "syntax error line 1 at position 45 unexpected 'ACCESS'.",
            refusal("CREATE SCHEMA n8s COMMENT='a' , WITH MANAGED ACCESS"));
        // A trailing comma after another clause is still refused at the word after it.
        assertEquals("SQL compilation error:\nsyntax error line 1 at position 30 unexpected '<EOF>'.",
            refusal("CREATE SCHEMA k1 COMMENT='a' ,"));
    }
}
