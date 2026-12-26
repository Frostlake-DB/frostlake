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

import org.slf4j.Logger;

/**
 * A statement's text as the engine's log shows it when the statement fails: on one line, its secrets masked (see
 * {@link SecretLiteralMask}), and no more than its first few hundred characters, with the length of the whole text
 * after them where it is longer. A statement may be megabytes long - an INSERT of a thousand rows - and a log that
 * repeats it whole for every failure is filled by a few of them. The whole text is logged at DEBUG only.
 */
public final class LoggedStatementText {

    /** The most characters of a failed statement an ERROR or WARN line shows. */
    public static final int MAX_CHARACTERS = 500;

    private LoggedStatementText() {
    }

    /**
     * A statement's text for a log line.
     *
     * @param sql the statement as written, or null
     * @return its masked text on one line, cut where it is long and then followed by the whole text's length
     */
    public static String brief(final String sql) {
        final String masked = SecretLiteralMask.of(sql);
        if (masked == null) {
            return null;
        }
        final StringBuilder line = new StringBuilder(Math.min(masked.length(), MAX_CHARACTERS + 64));
        boolean gap = false;
        int shown = 0;
        int at = 0;
        while (at < masked.length() && shown < MAX_CHARACTERS) {
            final int point = masked.codePointAt(at);
            at += Character.charCount(point);
            if (Character.isWhitespace(point)) {
                // A line break, and the indentation after it, is one space of the line.
                gap = line.length() > 0;
                continue;
            }
            if (gap) {
                line.append(' ');
                shown++;
                gap = false;
            }
            line.appendCodePoint(point);
            shown++;
        }
        if (at < masked.length()) {
            line.append(" ... (").append(masked.codePointCount(0, masked.length())).append(" characters)");
        }
        return line.toString();
    }

    /**
     * Logs a failed statement's whole text, its secrets masked, where the log is read at DEBUG.
     *
     * @param logger the log of the class the statement failed in
     * @param sql    the statement as written
     */
    public static void wholeAtDebug(final Logger logger, final String sql) {
        if (logger.isDebugEnabled()) {
            logger.debug("Whole text of the failed statement:\n{}", SecretLiteralMask.of(sql));
        }
    }
}
