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

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.Test;

/**
 * A CREATE SCHEMA takes WITH MANAGED ACCESS before any other clause and its tag clause last (live-verified): WITH
 * MANAGED ACCESS written after another clause, itself included, is a syntax error at its MANAGED, and anything after
 * the tag clause at its first word - at the comma before it, at the word after a WITH. A COMMENT of NULL sets no
 * comment, the last COMMENT written counting, and is the property written twice beside another COMMENT; a CREATE
 * DATABASE reads it too. A property written twice is refused ahead of a session variable it names that is not set,
 * a sequence's too.
 */
public class SchemaClauseRepeatsTest extends MeasuredCellsTestSupport {

    private static final String COMMENT = "REFUSED SQL compilation error: | duplicate property 'COMMENT';";

    private static String syntaxAt(final int position, final String word) {
        return "REFUSED SQL compilation error: | syntax error line 1 at position " + position + " unexpected '" + word
            + "'.";
    }

    @Test
    public void managedAccessComesFirst() {
        engine.execute("CREATE TAG PUBLIC.tg2");
        assertCells(new String[][] {
            {"CREATE SCHEMA es4 WITH MANAGED ACCESS WITH MANAGED ACCESS", syntaxAt(43, "MANAGED")},
            {"CREATE SCHEMA r4 COMMENT='a' WITH MANAGED ACCESS", syntaxAt(34, "MANAGED")},
            {"CREATE SCHEMA r4b DATA_RETENTION_TIME_IN_DAYS=1 WITH MANAGED ACCESS COMMENT='x'", syntaxAt(53, "MANAGED")},
            {"CREATE SCHEMA r3 TAG (PUBLIC.tg2='a') WITH MANAGED ACCESS", syntaxAt(43, "MANAGED")},
            {"CREATE SCHEMA r6c WITH TAG (PUBLIC.tg2='a') WITH MANAGED ACCESS", syntaxAt(49, "MANAGED")},
            {"CREATE SCHEMA n10s CLONE PUBLIC WITH MANAGED ACCESS WITH MANAGED ACCESS", syntaxAt(57, "MANAGED")},
            {"CREATE SCHEMA hs14 WITH MANAGED ACCESS COMMENT='a' COMMENT='b'", COMMENT},
        });
    }

    @Test
    public void theTagClauseComesLast() {
        engine.execute("CREATE TAG PUBLIC.tg2");
        assertCells(new String[][] {
            {"CREATE SCHEMA es5 TAG (a='1') TAG (b='2')", syntaxAt(30, "TAG")},
            {"CREATE SCHEMA hs12 COMMENT='a' TAG (t='1') COMMENT='b'", syntaxAt(43, "COMMENT")},
            {"CREATE SCHEMA r5 TAG (PUBLIC.tg2='a') WITH TAG (PUBLIC.tg2='b')", syntaxAt(43, "TAG")},
            {"CREATE SCHEMA r6h WITH TAG (PUBLIC.tg2='a') WITH TAG (PUBLIC.tg2='b')", syntaxAt(49, "TAG")},
            {"CREATE SCHEMA r6 TAG (PUBLIC.tg2='a'), COMMENT='b'", syntaxAt(37, ",")},
            {"CREATE SCHEMA r6i TAG (PUBLIC.tg2='a') DATA_RETENTION_TIME_IN_DAYS=1",
                syntaxAt(39, "DATA_RETENTION_TIME_IN_DAYS")},
            {"CREATE SCHEMA r6j TAG (PUBLIC.tg2='a') FOO=1", syntaxAt(39, "FOO")},
            {"CREATE SCHEMA r13 TAG (PUBLIC.tg2='a') COMMENT=NULL", syntaxAt(39, "COMMENT")},
            {"CREATE SCHEMA n9s WITH MANAGED ACCESS TAG (PUBLIC.nosuch='a') COMMENT='x'", syntaxAt(62, "COMMENT")},
        });
    }

    @Test
    public void aCommentOfNullSetsNone() {
        assertCells(new String[][] {
            {"CREATE SCHEMA r1 COMMENT=NULL", "Schema R1 successfully created."},
            {"SHOW SCHEMAS LIKE 'R1' ->> SELECT \"comment\" FROM $1", ""},
            {"CREATE SCHEMA r2 comment='a' COMMENT=NULL", "Schema R2 successfully created."},
            {"SHOW SCHEMAS LIKE 'R2' ->> SELECT \"comment\" FROM $1", ""},
            {"CREATE SCHEMA n7s comment='a' COMMENT='b'", "Schema N7S successfully created."},
            {"SHOW SCHEMAS LIKE 'N7S' ->> SELECT \"comment\" FROM $1", "b"},
            {"CREATE SCHEMA r8b COMMENT=NULL comment=NULL", "Schema R8B successfully created."},
            {"CREATE SCHEMA r14 COMMENT=NULL, DATA_RETENTION_TIME_IN_DAYS=1", "Schema R14 successfully created."},
            {"CREATE OR ALTER SCHEMA r9 COMMENT=NULL", "Schema R9 successfully created."},
            {"CREATE SCHEMA hs10 COMMENT='a' COMMENT=NULL", COMMENT},
            {"CREATE SCHEMA r8 COMMENT=NULL COMMENT=NULL", COMMENT},
            {block("CREATE SCHEMA r7c COMMENT=NULL"), "ok"},
            {block("CREATE DATABASE prb_never_made COMMENT=NULL"), "ok"},
            {block("CREATE DATABASE prb_never_made COMMENT='a' COMMENT=NULL"), COMMENT},
        });
    }

    @Test
    public void aRepeatIsRefusedBeforeAnUnsetVariable() {
        assertCells(new String[][] {
            {"CREATE SCHEMA hs11 DATA_RETENTION_TIME_IN_DAYS=$sc_unset DATA_RETENTION_TIME_IN_DAYS=1",
                "REFUSED SQL compilation error: | duplicate property 'DATA_RETENTION_TIME_IN_DAYS';"},
            {"CREATE SEQUENCE kq11 COMMENT=$sc_unset COMMENT='b'", COMMENT},
        });
    }

    /** An anonymous block holding the statement in a branch that never runs. */
    private static String block(final String statement) {
        return "EXECUTE IMMEDIATE $$BEGIN IF (FALSE) THEN " + statement + "; END IF; RETURN 'ok'; END$$";
    }
}
