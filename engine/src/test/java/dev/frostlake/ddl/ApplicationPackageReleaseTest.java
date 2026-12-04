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
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ALTER APPLICATION PACKAGE's version, patch, release directive and release channel actions and ALTER APPLICATION's
 * UPGRADE: read, and answered by the missing package or application, as the account answers them (live-verified).
 * No application package and no application is modelled, so each one named is missing. A guarded UPGRADE of a
 * missing application still looks up the directory it names.
 */
public class ApplicationPackageReleaseTest extends MeasuredCellsTestSupport {

    private static final String MISSING_PACKAGE = "REFUSED SQL compilation error: | Application package 'X' does not "
        + "exist or not authorized. Your primary role <ROLE> must have USAGE or any other privilege granted on "
        + "DATABASE X.";

    private static final String MISSING_APPLICATION = "REFUSED SQL compilation error: | Application 'X' does not "
        + "exist or not authorized. Your primary role <ROLE> must have USAGE or any other privilege granted on "
        + "DATABASE X.";

    private static final String NO_OBJECT = "REFUSED SQL compilation error: | Object does not exist, or operation "
        + "cannot be performed.";

    private static String syntaxAt(final int position, final String token) {
        return "REFUSED SQL compilation error: | syntax error line 1 at position " + position + " unexpected '"
            + token + "'.";
    }

    @Test
    public void releaseActionsLookThePackageUp() {
        final String[] statements = {
            "ALTER APPLICATION PACKAGE x SET DEFAULT RELEASE DIRECTIVE VERSION = v1 PATCH = 0",
            "ALTER APPLICATION PACKAGE x ADD VERSION v1 USING '@s/p'",
            "ALTER APPLICATION PACKAGE x ADD VERSION v1 USING '@s/p' LABEL = 'l'",
            "ALTER APPLICATION PACKAGE x ADD VERSION USING '@s/p'",
            "ALTER APPLICATION PACKAGE x ADD VERSION \"v1\" USING '@s/p'",
            "ALTER APPLICATION PACKAGE x ADD VERSION v1 USING @s/p",
            "ALTER APPLICATION PACKAGE x DROP VERSION v1",
            "ALTER APPLICATION PACKAGE x DROP VERSION \"v1\"",
            "ALTER APPLICATION PACKAGE x ADD PATCH FOR VERSION v1 USING '@s/p'",
            "ALTER APPLICATION PACKAGE x ADD PATCH 3 FOR VERSION v1 USING '@s/p'",
            "ALTER APPLICATION PACKAGE x ADD PATCH FOR VERSION USING '@s/p'",
            "ALTER APPLICATION PACKAGE x ADD PATCH 3 FOR VERSION v1 USING '@s/p' LABEL = 'x'",
            "ALTER APPLICATION PACKAGE x SET RELEASE DIRECTIVE d ACCOUNTS = (o.a) VERSION = v1 PATCH = 0",
            "ALTER APPLICATION PACKAGE x SET RELEASE DIRECTIVE d ACCOUNTS = (a) VERSION = v1 PATCH = 0",
            "ALTER APPLICATION PACKAGE x UNSET RELEASE DIRECTIVE d",
            "ALTER APPLICATION PACKAGE x MODIFY RELEASE DIRECTIVE d VERSION = v1 PATCH = 0",
            "ALTER APPLICATION PACKAGE x MODIFY RELEASE CHANNEL DEFAULT ADD VERSION v1",
            "ALTER APPLICATION PACKAGE x MODIFY RELEASE CHANNEL DEFAULT DROP VERSION v1",
            "ALTER APPLICATION PACKAGE x MODIFY RELEASE CHANNEL \"QA\" ADD VERSION v1",
            "ALTER APPLICATION PACKAGE x MODIFY RELEASE CHANNEL ALPHA SET ACCOUNTS = (o.a)",
            "ALTER APPLICATION PACKAGE x MODIFY RELEASE CHANNEL DEFAULT ADD ACCOUNTS = (o.a)",
            "ALTER APPLICATION PACKAGE x MODIFY RELEASE CHANNEL DEFAULT REMOVE ACCOUNTS = (o.a)",
            "ALTER APPLICATION PACKAGE x MODIFY RELEASE CHANNEL QA ADD ACCOUNTS = (a.b.c)",
            "ALTER APPLICATION PACKAGE x MODIFY RELEASE CHANNEL QA UNSET RELEASE DIRECTIVE d",
            "ALTER APPLICATION PACKAGE x MODIFY RELEASE CHANNEL QA MODIFY RELEASE DIRECTIVE d VERSION = v1 PATCH = 0",
            "ALTER APPLICATION PACKAGE x MODIFY RELEASE CHANNEL QA SET RELEASE DIRECTIVE d ACCOUNTS = (o.a) "
                + "VERSION = v1 PATCH = 0",
            "ALTER APPLICATION PACKAGE x MODIFY RELEASE CHANNEL DEFAULT SET DEFAULT RELEASE DIRECTIVE VERSION = v1 "
                + "PATCH = 0",
            "ALTER APPLICATION PACKAGE x REGISTER VERSION v1 USING '@s/p'",
            "ALTER APPLICATION PACKAGE x REGISTER VERSION v1 USING '@s/p' LABEL = 'l'",
            "ALTER APPLICATION PACKAGE x DEREGISTER VERSION v1",
            "ALTER APPLICATION PACKAGE IDENTIFIER('x') ADD VERSION v1 USING '@s/p'",
            "ALTER APPLICATION PACKAGE x MODIFY RELEASE DIRECTIVE DEFAULT VERSION = v PATCH = 0",
        };
        for (final String sql : statements) {
            assertAnswer(MISSING_PACKAGE, sql);
        }
        assertCells(new String[][] {
            {"ALTER APPLICATION PACKAGE a.b ADD VERSION v1 USING '@s/p'", NO_OBJECT},
            {"ALTER APPLICATION PACKAGE a.b.c DROP VERSION v1", NO_OBJECT},
            {"ALTER APPLICATION PACKAGE PACKAGE ADD VERSION v USING '@s'",
                "REFUSED SQL compilation error: | Application package 'PACKAGE' does not exist or not authorized. "
                + "Your primary role <ROLE> must have USAGE or any other privilege granted on DATABASE PACKAGE."},
        });
    }

    @Test
    public void upgradeLooksTheApplicationUp() {
        final String[] statements = {
            "ALTER APPLICATION x UPGRADE",
            "ALTER APPLICATION x upgrade",
            "ALTER APPLICATION x UPGRADE USING '@s/p'",
            "ALTER APPLICATION x UPGRADE USING @s/p",
            "ALTER APPLICATION x UPGRADE USING VERSION v1",
            "ALTER APPLICATION x UPGRADE USING VERSION v1 PATCH 0",
            "ALTER APPLICATION x UPGRADE USING VERSION \"v1\" PATCH 0",
            "ALTER APPLICATION IDENTIFIER('x') UPGRADE",
        };
        for (final String sql : statements) {
            assertAnswer(MISSING_APPLICATION, sql);
        }
        assertCells(new String[][] {
            {"ALTER APPLICATION IF EXISTS x UPGRADE", "Statement executed successfully."},
            {"ALTER APPLICATION upgrade UPGRADE", "REFUSED SQL compilation error: | Application 'UPGRADE' does not "
                + "exist or not authorized. Your primary role <ROLE> must have USAGE or any other privilege granted "
                + "on DATABASE UPGRADE."},
            {"ALTER APPLICATION PACKAGE upgrade SET COMMENT = 'c'", "REFUSED SQL compilation error: | Application "
                + "package 'UPGRADE' does not exist or not authorized. Your primary role <ROLE> must have USAGE or any "
                + "other privilege granted on DATABASE UPGRADE."},
            {"SELECT 1 upgrade", "1"},
            {"ALTER APPLICATION a.b UPGRADE", NO_OBJECT},
            {"ALTER APPLICATION a.b.c UPGRADE", NO_OBJECT},
        });
    }

    @Test
    public void malformedReleaseActionsAreRefusedWhereTheAccountStops() {
        assertCells(new String[][] {
            {"ALTER APPLICATION PACKAGE x DROP VERSION", syntaxAt(40, "<EOF>")},
            {"ALTER APPLICATION PACKAGE x ADD VERSION v1", syntaxAt(42, "<EOF>")},
            {"ALTER APPLICATION PACKAGE x SET DEFAULT RELEASE DIRECTIVE VERSION = v1", syntaxAt(70, "<EOF>")},
            {"ALTER APPLICATION PACKAGE x UPGRADE", syntaxAt(28, "UPGRADE")},
            {"ALTER APPLICATION x ADD VERSION v1 USING '@s/p'", syntaxAt(24, "VERSION")},
            {"ALTER APPLICATION PACKAGE IF EXISTS x ADD VERSION v1 USING '@s/p'", syntaxAt(38, "ADD")},
            {"ALTER APPLICATION PACKAGE IF EXISTS x DROP VERSION v1", syntaxAt(38, "DROP")},
            {"ALTER APPLICATION PACKAGE IF EXISTS x ADD PATCH FOR VERSION v1 USING '@s/p'", syntaxAt(38, "ADD")},
            {"ALTER APPLICATION PACKAGE IF EXISTS x ADD foo", syntaxAt(38, "ADD")},
            {"ALTER APPLICATION PACKAGE IF EXISTS x MODIFY RELEASE CHANNEL DEFAULT ADD VERSION v1",
                syntaxAt(38, "MODIFY")},
            {"ALTER APPLICATION PACKAGE IF EXISTS x REGISTER VERSION v1 USING '@s/p'", syntaxAt(38, "REGISTER")},
            {"ALTER APPLICATION x UPGRADE junk", syntaxAt(28, "junk")},
            {"ALTER APPLICATION x UPGRADE USING", syntaxAt(33, "<EOF>")},
            {"ALTER APPLICATION x UPGRADE USING VERSION", syntaxAt(41, "<EOF>")},
            {"ALTER APPLICATION x UPGRADE USING VERSION v1 PATCH = 0", syntaxAt(45, "PATCH")},
            {"ALTER APPLICATION x UPGRADE USING VERSION v1 PATCH", syntaxAt(45, "PATCH")},
            {"ALTER APPLICATION x UPGRADE USING PATCH 0", syntaxAt(34, "PATCH")},
            {"ALTER APPLICATION x UPGRADE USING '@s/p' junk", syntaxAt(41, "junk")},
            {"ALTER APPLICATION x UPGRADE USING VERSION 'v1' PATCH 0", syntaxAt(42, "'v1'")},
            {"ALTER APPLICATION x UPGRADE USING VERSION v1 PATCH 0 junk", syntaxAt(53, "junk")},
            {"ALTER APPLICATION IF EXISTS x UPGRADE junk", syntaxAt(38, "junk")},
            {"ALTER APPLICATION PACKAGE x", syntaxAt(27, "<EOF>")},
            {"ALTER APPLICATION x", syntaxAt(19, "<EOF>")},
            {"ALTER APPLICATION PACKAGE x foo", syntaxAt(28, "foo")},
            {"ALTER APPLICATION x foo", syntaxAt(20, "foo")},
            {"ALTER APPLICATION x foo USING '@s/p'", syntaxAt(20, "foo")},
            {"ALTER APPLICATION PACKAGE x ADD foo", syntaxAt(32, "foo")},
            {"ALTER APPLICATION PACKAGE x DROP foo", syntaxAt(33, "foo")},
            {"ALTER APPLICATION PACKAGE x DROP PATCH 1 FOR VERSION v1", syntaxAt(33, "PATCH")},
            {"ALTER APPLICATION PACKAGE x ADD foo FOR VERSION v USING '@s'", syntaxAt(32, "foo")},
            {"ALTER APPLICATION PACKAGE x ADD PATCH 1", syntaxAt(39, "<EOF>")},
            {"ALTER APPLICATION PACKAGE x ADD PATCH FOR VERSION v1", syntaxAt(52, "<EOF>")},
            {"ALTER APPLICATION PACKAGE x ADD VERSION v1 USING '@s/p' LABEL 'l'", syntaxAt(62, "'l'")},
            {"ALTER APPLICATION PACKAGE x ADD VERSION v1 USING '@s/p' LABEL = l", syntaxAt(64, "l")},
            {"ALTER APPLICATION PACKAGE x ADD VERSION v USING '@s' foo = 'l'", syntaxAt(53, "foo")},
            {"ALTER APPLICATION PACKAGE x ADD VERSION 'v1' USING '@s/p'", syntaxAt(40, "'v1'")},
            {"ALTER APPLICATION PACKAGE x DROP VERSION 'v1'", syntaxAt(41, "'v1'")},
            {"ALTER APPLICATION PACKAGE x ADD VERSION IF NOT EXISTS v USING '@s'", syntaxAt(43, "NOT")},
            {"ALTER APPLICATION PACKAGE x DEREGISTER VERSION", syntaxAt(46, "<EOF>")},
            {"ALTER APPLICATION PACKAGE x SET DEFAULT RELEASE DIRECTIVE VERSION = 'v1' PATCH = 0",
                syntaxAt(68, "'v1'")},
            {"ALTER APPLICATION PACKAGE x SET DEFAULT RELEASE DIRECTIVE PATCH = 0 VERSION = v1", syntaxAt(58, "PATCH")},
            {"ALTER APPLICATION PACKAGE x SET DEFAULT RELEASE DIRECTIVE VERSION = v1 PATCH = -1", syntaxAt(79, "-")},
            {"ALTER APPLICATION PACKAGE x SET DEFAULT RELEASE DIRECTIVE VERSION = v foo = 0", syntaxAt(70, "foo")},
            {"ALTER APPLICATION PACKAGE x SET DEFAULT foo DIRECTIVE VERSION = v PATCH = 0", syntaxAt(40, "foo")},
            {"ALTER APPLICATION PACKAGE x SET RELEASE foo", syntaxAt(40, "foo")},
            {"ALTER APPLICATION PACKAGE x SET RELEASE DIRECTIVE d VERSION = v1 PATCH = 0", syntaxAt(52, "VERSION")},
            {"ALTER APPLICATION PACKAGE x SET RELEASE DIRECTIVE d ACCOUNTS = () VERSION = v1 PATCH = 0",
                syntaxAt(64, ")")},
            {"ALTER APPLICATION PACKAGE x UNSET RELEASE DIRECTIVE", syntaxAt(51, "<EOF>")},
            {"ALTER APPLICATION PACKAGE x MODIFY junk", syntaxAt(35, "junk")},
            {"ALTER APPLICATION PACKAGE x MODIFY foo CHANNEL QA ADD VERSION v", syntaxAt(35, "foo")},
            {"ALTER APPLICATION PACKAGE x MODIFY RELEASE foo", syntaxAt(43, "foo")},
            {"ALTER APPLICATION PACKAGE x MODIFY RELEASE foo QA ADD VERSION v", syntaxAt(43, "foo")},
            {"ALTER APPLICATION PACKAGE x MODIFY RELEASE CHANNEL", syntaxAt(50, "<EOF>")},
            {"ALTER APPLICATION PACKAGE x MODIFY RELEASE CHANNEL DEFAULT", syntaxAt(58, "<EOF>")},
            {"ALTER APPLICATION PACKAGE x MODIFY RELEASE CHANNEL 'QA' ADD VERSION v1", syntaxAt(51, "'QA'")},
            {"ALTER APPLICATION PACKAGE x MODIFY RELEASE CHANNEL DEFAULT UNSET ACCOUNTS", syntaxAt(65, "ACCOUNTS")},
            {"ALTER APPLICATION PACKAGE x MODIFY RELEASE CHANNEL QA ADD ACCOUNTS (a)", syntaxAt(67, "(")},
            {"ALTER APPLICATION PACKAGE x MODIFY RELEASE CHANNEL QA VERSION = v PATCH = 0", syntaxAt(54, "VERSION")},
            {"ALTER APPLICATION PACKAGE x MODIFY RELEASE DIRECTIVE d ADD VERSION v", syntaxAt(59, "VERSION")},
            {"ALTER APPLICATION PACKAGE x REGISTER VERSION v1", syntaxAt(47, "<EOF>")},
            {"ALTER APPLICATION PACKAGE x DEREGISTER VERSION v1 USING '@s'", syntaxAt(50, "USING")},
            {"ALTER APPLICATION PACKAGE x foo VERSION v1 USING '@s'", syntaxAt(28, "foo")},
        });
    }

    private void assertRefused(final String sql, final String... sentences) {
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        });
        for (final String sentence : sentences) {
            assertTrue(refused.getMessage().contains(sentence), sql + ": " + refused.getMessage());
        }
    }

    @Test
    public void guardedUpgradeLooksItsDirectoryUp() {
        engine.execute("CREATE OR REPLACE STAGE s2");
        final String db = answer("SELECT CURRENT_DATABASE()");
        final String schema = answer("SELECT CURRENT_SCHEMA()");
        final String path = db + "." + schema + ".";
        assertRefused("ALTER APPLICATION IF EXISTS x UPGRADE USING '@s/p'",
            "Stage '" + path + "S' does not exist or not authorized.");
        assertRefused("ALTER APPLICATION IF EXISTS x UPGRADE USING @s/p",
            "Stage '" + path + "S' does not exist or not authorized.");
        assertRefused("ALTER APPLICATION IF EXISTS x UPGRADE USING '@s'",
            "Stage '" + path + "S' does not exist or not authorized.");
        assertRefused("ALTER APPLICATION IF EXISTS x UPGRADE USING '@" + schema + ".s/p'",
            "Stage '" + path + "S' does not exist or not authorized.");
        assertRefused("ALTER APPLICATION IF EXISTS x UPGRADE USING '@\"s2\"/p'",
            "Stage '" + path + "\"s2\"' does not exist or not authorized.");
        assertRefused("ALTER APPLICATION IF EXISTS x UPGRADE USING '@%t/p'",
            "Stage '" + path + "\"%T\"' does not exist or not authorized.");
        assertRefused("ALTER APPLICATION IF EXISTS x UPGRADE USING '@nodb_g9.nosch.s/p'",
            "Database 'NODB_G9' does not exist or not authorized.");
        assertRefused("ALTER APPLICATION IF EXISTS x UPGRADE USING '@nosch_g9.s/p'",
            "Schema '" + db + ".NOSCH_G9' does not exist or not authorized.");
        assertRefused("ALTER APPLICATION IF EXISTS x UPGRADE USING '@~/p'",
            "Unsupported type of stage to create an application in development mode: USER STAGE.");
        assertRefused("ALTER APPLICATION IF EXISTS x UPGRADE USING 's/p'", "invalid URL prefix found in: 's/p'");
        assertRefused("ALTER APPLICATION IF EXISTS x UPGRADE USING ''", "invalid URL prefix found in: ''");
        // The application is looked up first: unguarded, a missing one is refused whatever the directory.
        assertRefused("ALTER APPLICATION x UPGRADE USING '@s/p'", "Application 'X' does not exist or not authorized.");
        assertCells(new String[][] {
            {"ALTER APPLICATION IF EXISTS x UPGRADE USING '@s2/p'", "Statement executed successfully."},
            {"ALTER APPLICATION IF EXISTS x UPGRADE USING @s2/p", "Statement executed successfully."},
            {"ALTER APPLICATION IF EXISTS x UPGRADE USING VERSION v1", "Statement executed successfully."},
        });
    }
}
