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

package dev.frostlake.metastore;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the query history keeps of a statement's text: its first hundred thousand characters (documented for
 * QUERY_TEXT: the limit is 100K characters, longer statements are truncated), counted as characters and not as the
 * units a text is stored in, with nothing standing for what is cut. A secret is masked before the text is cut, the
 * hash is of the whole text, and a statement and the text a task or an alert compares it with are cut alike.
 */
public class QueryHistoryTextLimitTest {

    private static final String F = "☺☺☺☺☺";

    private static String repeated(final String piece, final int characters) {
        final StringBuilder text = new StringBuilder(characters);
        while (text.length() < characters) {
            text.append(piece);
        }
        return text.substring(0, characters);
    }

    private static QueryHistory listedAs(final String text) {
        return new QueryHistory(text, "D", "S", "W", "U", "R");
    }

    @Test
    public void aTextOfAHundredThousandCharactersIsKeptWhole() {
        final String text = "SELECT '" + repeated("x", QueryHistory.MAX_TEXT_CHARACTERS - 9) + "'";
        assertEquals(100_000, text.length());
        assertSame(text, listedAs(text).getQueryText());
        assertSame(text, QueryHistory.listed(text));
    }

    @Test
    public void aLongerTextIsCutAfterItsHundredThousandthCharacter() {
        final String text = "SELECT '" + repeated("0123456789", 250_000) + "' AS tail_marker";
        final String kept = listedAs(text).getQueryText();
        assertEquals(text.substring(0, 100_000), kept);
        final String oneMore = "SELECT '" + repeated("x", 100_000 - 9) + "'!";
        assertEquals(100_001, oneMore.length());
        assertEquals(oneMore.substring(0, 100_000), listedAs(oneMore).getQueryText());
    }

    @Test
    public void charactersAreCountedNotTheUnitsATextIsStoredIn() {
        // Each face outside the basic plane is one character and two units.
        final String face = new String(Character.toChars(0x1F600));
        final String whole = "SELECT '" + repeated(face, 2 * (100_000 - 9)) + "'";
        assertEquals(100_000, whole.codePointCount(0, whole.length()));
        assertSame(whole, listedAs(whole).getQueryText());
        final String longer = "SELECT '" + repeated(face, 2 * 100_000) + "'";
        final String kept = listedAs(longer).getQueryText();
        assertEquals(100_000, kept.codePointCount(0, kept.length()));
        assertTrue(longer.startsWith(kept));
        assertTrue(kept.endsWith(face), "no character is cut in two");
    }

    @Test
    public void aSecretIsMaskedBeforeTheTextIsCut() {
        final String head = "CREATE OR REPLACE SECRET lim_s TYPE = GENERIC_STRING /*";
        final String beforeSecret = "*/ SECRET_STRING = '";
        // The cut falls after the second face of the mask: the secret's own characters would end the text there
        // were it cut as written.
        final int padding = 100_000 - head.length() - beforeSecret.length() - 2;
        final String text = head + repeated("p", padding) + beforeSecret + "plainsecretvalue' COMMENT = 'c'";
        final String kept = listedAs(text).getQueryText();
        assertEquals(100_000, kept.length());
        assertEquals("*/ SECRET_STRING = '☺☺", kept.substring(kept.length() - beforeSecret.length() - 2));
        assertFalse(kept.contains("plain"), "no part of the secret is listed");
        // The whole masked text is what is cut.
        assertEquals((head + repeated("p", padding) + beforeSecret + F + "' COMMENT = 'c'").substring(0, 100_000),
            kept);
    }

    @Test
    public void aSecretPastTheCutLeavesNoTraceAndOneBeforeItIsMasked() {
        final String text = "CREATE OR REPLACE SECRET lim_s TYPE = GENERIC_STRING SECRET_STRING = 'plainfirst' COMMENT"
            + " = '" + repeated("c", 120_000) + "'";
        final String kept = listedAs(text).getQueryText();
        assertEquals(100_000, kept.length());
        assertTrue(kept.startsWith(
            "CREATE OR REPLACE SECRET lim_s TYPE = GENERIC_STRING SECRET_STRING = '" + F + "' COMMENT = 'ccc"), kept
            .substring(0, 120));
    }

    @Test
    public void theTextAStatementIsListedUnderInsteadIsCutToo() {
        final QueryHistory row = listedAs("EXECUTE IMMEDIATE $$ ... $$");
        final String ran = "SELECT '" + repeated("y", 130_000) + "'";
        row.listAs(ran);
        assertEquals(ran.substring(0, 100_000), row.getQueryText());
    }

    @Test
    public void theHashIsOfTheWholeText() {
        final String shared = "SELECT '" + repeated("z", 150_000);
        final QueryHistory one = listedAs(shared + "1'");
        final QueryHistory other = listedAs(shared + "2'");
        assertEquals(one.getQueryText(), other.getQueryText(), "the two are listed alike");
        assertNotEquals(one.getQueryTextHash(), other.getQueryTextHash());
        assertEquals(QueryTextHash.of(shared + "1'"), one.getQueryTextHash());
        // A text listed whole hashes as it is listed.
        assertEquals(32, listedAs("SELECT 1").getQueryTextHash().length());
        assertEquals(QueryTextHash.of("SELECT 1"), listedAs("SELECT 1").getQueryTextHash());
    }

    @Test
    public void aStatementAndTheTextItIsComparedWithAreCutAlike() {
        // A task's run is told from the history by the text its statement is listed under.
        final String statement = "INSERT INTO t SELECT '" + repeated("w", 200_000) + "'";
        assertEquals(QueryHistory.listed(statement), listedAs(statement).getQueryText());
    }

    @Test
    public void aLeadingCommentGoesBeforeTheCharactersAreCounted() {
        final String statement = "SELECT '" + repeated("v", 100_000 - 9) + "'";
        final String kept = listedAs("/* " + repeated("c", 5_000) + " */ " + statement).getQueryText();
        assertEquals(statement, kept);
    }
}
