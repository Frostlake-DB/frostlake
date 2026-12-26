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

package dev.frostlake.parser;

import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.Test;

/**
 * A DESC of a word that is no kind is refused at the DESC, a listing of a user's key pairs names the word that is no
 * USER and the token after it, and an IDENTIFIER() reference the text ends in is refused at the end.
 */
public class DescribedWordAndUserListingLinesTest extends MeasuredCellsTestSupport {

    @Test
    public void aWordThatIsNoKindIsRefusedAtTheDesc() {
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 0 unexpected 'DESC'.",
            "DESC WORKLOAD x");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 0 unexpected 'DESC'.",
            "DESC ALIAS x");
        assertEngineAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 0 unexpected 'DESCRIBE'.",
            "DESCRIBE WORKLOAD x");
    }

    @Test
    public void keyPairsNameTwoTokens() {
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 24 unexpected 'ROLE'. | syntax "
            + "error line 1 at position 29 unexpected 'r'.",
            "SHOW USER KEY PAIRS FOR ROLE r");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 24 unexpected 'x'. | syntax error "
            + "line 1 at position 26 unexpected 'y'.",
            "SHOW USER KEY PAIRS FOR x y");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 24 unexpected 'ROLE'. | syntax "
            + "error line 1 at position 29 unexpected ''a''.",
            "SHOW USER KEY PAIRS FOR ROLE 'a'");
        assertEngineAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 24 unexpected 'ROLE'.",
            "SHOW USER KEY PAIRS FOR ROLE");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 41 unexpected 'ROLE'.",
            "SHOW USER PROGRAMMATIC ACCESS TOKENS FOR ROLE r");
    }

    @Test
    public void aReferenceLeftOpenIsRefusedAtTheEnd() {
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 57 unexpected '<EOF>'.",
            "SHOW USER PROGRAMMATIC ACCESS TOKENS FOR USER IDENTIFIER(");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 40 unexpected '<EOF>'.",
            "SHOW USER KEY PAIRS FOR USER IDENTIFIER(");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 47 unexpected '<EOF>'.",
            "SHOW USER KEY PAIRS FOR USER IDENTIFIER('USER3'");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 78 unexpected '<EOF>'.",
            "SHOW USER WORKLOAD IDENTITY AUTHENTICATION METHODS FOR USER IDENTIFIER('USER3'");
    }
}
