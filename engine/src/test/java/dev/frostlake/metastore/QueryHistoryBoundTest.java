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

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The bound on the query history holds whatever ends beside the forgetting of a session's rows: a row the history
 * dropped as its oldest while a session's rows were being forgotten is counted out once, so the history never comes
 * to hold more rows than its bound.
 */
public class QueryHistoryBoundTest {

    private static QueryHistory statementOf(final long session, final String text) {
        final QueryHistory query = new QueryHistory(text, "D", "S", "W", "U", "R");
        query.setSessionId(Long.valueOf(session));
        return query;
    }

    private static List<String> texts(final QueryHistoryTracker tracker) {
        final List<String> texts = new ArrayList<String>();
        for (final QueryHistory query : tracker.getAllHistory()) {
            texts.add(query.getQueryText());
        }
        return texts;
    }

    @Test
    public void aRowDroppedAsTheOldestWhileItsSessionIsForgottenIsCountedOutOnce() {
        final QueryHistoryTracker tracker = new QueryHistoryTracker(2);
        // The oldest row is read as the forgetting comes to it, and a statement of another session ends just then:
        // the history, at its bound, drops the oldest row for the new one.
        final QueryHistory oldest = new QueryHistory("SELECT 1", "D", "S", "W", "U", "R") {
            private boolean ended;

            @Override
            public Long getSessionId() {
                if (!ended) {
                    ended = true;
                    tracker.addQuery(statementOf(8L, "SELECT 3"));
                }
                return Long.valueOf(7L);
            }
        };
        tracker.addQuery(oldest);
        tracker.addQuery(statementOf(8L, "SELECT 2"));
        assertEquals(2, tracker.size());

        tracker.forgetSession(7L);
        assertEquals(2, tracker.size(), "the two rows of the other session");

        tracker.addQuery(statementOf(8L, "SELECT 4"));
        assertEquals(2, tracker.size(), "the history holds no more rows than its bound");
        final List<String> held = texts(tracker);
        assertTrue(held.contains("SELECT 3") && held.contains("SELECT 4"), "the two newest rows: " + held);
    }

    @Test
    public void forgettingASessionTakesItsRowsAndLeavesRoomForAsMany() {
        final QueryHistoryTracker tracker = new QueryHistoryTracker(3);
        tracker.addQuery(statementOf(7L, "SELECT 1"));
        tracker.addQuery(statementOf(8L, "SELECT 2"));
        tracker.addQuery(statementOf(7L, "SELECT 3"));
        tracker.forgetSession(7L);
        assertEquals(1, tracker.size());
        tracker.addQuery(statementOf(8L, "SELECT 4"));
        tracker.addQuery(statementOf(8L, "SELECT 5"));
        assertEquals(3, tracker.size(), "room for the two forgotten");
        tracker.addQuery(statementOf(8L, "SELECT 6"));
        assertEquals(3, tracker.size());
        final List<String> held = texts(tracker);
        assertTrue(held.contains("SELECT 4") && held.contains("SELECT 5") && held.contains("SELECT 6"),
            "the three newest rows: " + held);
    }
}
