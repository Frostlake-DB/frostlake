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
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A failed statement's text as a log line shows it: one line, secrets masked, and the first five hundred characters
 * of a long text followed by the whole text's length.
 */
public class LoggedStatementTextTest {

    @Test
    public void aShortStatementIsShownWholeOnOneLine() {
        assertEquals("SELECT a, b FROM t WHERE a = 1",
            LoggedStatementText.brief("SELECT a,\n       b\r\n  FROM t\n\tWHERE a = 1\n"));
        assertEquals("SELECT 1", LoggedStatementText.brief("   SELECT 1"));
        assertNull(LoggedStatementText.brief(null));
        assertEquals("", LoggedStatementText.brief(""));
    }

    @Test
    public void aLongStatementIsCutAndFollowedByItsLength() {
        final StringBuilder values = new StringBuilder("INSERT INTO t VALUES ");
        for (int i = 0; i < 20_000; i++) {
            values.append(i == 0 ? "" : ", ").append("(").append(i).append(")");
        }
        final String text = values.toString();
        final String shown = LoggedStatementText.brief(text);
        assertEquals(text.substring(0, 500) + " ... (" + text.length() + " characters)", shown);
    }

    @Test
    public void aTextOfFiveHundredCharactersIsShownWhole() {
        final StringBuilder text = new StringBuilder("SELECT '");
        while (text.length() < 499) {
            text.append('x');
        }
        text.append('\'');
        assertEquals(text.toString(), LoggedStatementText.brief(text.toString()));
    }

    @Test
    public void aSecretIsMaskedBeforeTheLineIsCut() {
        final StringBuilder padding = new StringBuilder();
        while (padding.length() < 430) {
            padding.append('p');
        }
        final String head = "CREATE SECRET s TYPE = GENERIC_STRING /*" + padding + "*/ SECRET_STRING = '";
        final String shown = LoggedStatementText.brief(head + "plainsecretvalueplainsecretvalue' COMMENT = 'c'");
        assertFalse(shown.contains("plain"), shown);
        // The line is cut where the secret's own characters would stand were it cut as written.
        assertEquals(head + "☺☺☺☺☺' COM ... (510 characters)", shown);
    }
}
