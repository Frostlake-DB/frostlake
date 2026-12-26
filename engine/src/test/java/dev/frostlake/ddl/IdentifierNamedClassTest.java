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

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.Test;

/** IDENTIFIER() names the object of a COMMENT ON whose class does not exist: the class is what is refused. */
public class IdentifierNamedClassTest extends MeasuredCellsTestSupport {

    @Test
    public void aCommentOnAMissingClass() {
        assertEquals("REFUSED SQL compilation error: Object type or Class 'FOO' does not exist or not authorized.",
            answer("COMMENT ON foo IDENTIFIER('bar') IS 'c'"));
    }
}
