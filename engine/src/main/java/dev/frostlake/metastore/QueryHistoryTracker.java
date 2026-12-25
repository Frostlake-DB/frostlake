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

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tracks query execution history for the entire Frostlake engine instance
 */
public class QueryHistoryTracker {
    private final ConcurrentLinkedQueue<QueryHistory> queryHistory;
    /** How many rows the history holds, counted beside it: the queue counts its rows by walking them. */
    private final AtomicInteger held = new AtomicInteger();
    /** The statements that have begun and not ended, in the order they began. */
    private final ConcurrentLinkedQueue<QueryHistory> running = new ConcurrentLinkedQueue<>();
    /** The replays of a former engine's logged statements, by the query ID each first answered with. */
    private final Map<String, QueryHistory> anchors = new ConcurrentHashMap<>();
    /**
     * The refreshes of dynamic tables the write-ahead log holds, oldest first and as many as the history keeps: each a
     * place the log's replay passes, by the ID of its row of the refresh history. No statement point names them.
     */
    private final Deque<QueryHistory> loggedRefreshes = new ConcurrentLinkedDeque<>();
    private final AtomicInteger heldRefreshes = new AtomicInteger();
    private final int maxHistorySize;
    private static final int DEFAULT_MAX_HISTORY_SIZE = 10000;

    public QueryHistoryTracker() {
        this(DEFAULT_MAX_HISTORY_SIZE);
    }

    public QueryHistoryTracker(final int maxHistorySize) {
        this.queryHistory = new ConcurrentLinkedQueue<>();
        this.maxHistorySize = maxHistorySize;
    }

    /**
     * Note a statement that has begun: it is listed as RUNNING until it ends.
     *
     * @param query the statement's row
     */
    public void begin(final QueryHistory query) {
        running.add(query);
    }

    /**
     * Note a statement that is over, whether or not it joined the history.
     *
     * @param query the statement's row
     */
    public void end(final QueryHistory query) {
        running.remove(query);
    }

    /**
     * The statements running now, oldest first.
     *
     * @return their rows
     */
    public List<QueryHistory> getRunning() {
        return new ArrayList<>(running);
    }

    /**
     * Add a query to history
     */
    public void addQuery(final QueryHistory query) {
        running.remove(query);
        queryHistory.add(query);
        held.incrementAndGet();

        // Maintain max size by removing oldest entries
        while (held.get() > maxHistorySize) {
            if (queryHistory.poll() == null) {
                break;
            }
            held.decrementAndGet();
        }
    }

    /**
     * Get all query history
     */
    public List<QueryHistory> getAllHistory() {
        return new ArrayList<>(queryHistory);
    }

    /**
     * Get query history with limit
     */
    public List<QueryHistory> getHistory(final int limit) {
        final List<QueryHistory> result = new ArrayList<>();
        int count = 0;

        // Return most recent queries first (reverse order)
        final List<QueryHistory> allHistory = getAllHistory();
        Collections.reverse(allHistory);

        for (final QueryHistory query : allHistory) {
            if (count >= limit) break;
            result.add(query);
            count++;
        }

        return result;
    }

    /**
     * Get query by ID: a query this engine ran, or one a former engine ran that the write-ahead log's replay ran again
     * (see {@link #anchor}).
     */
    public QueryHistory getQueryById(final String queryId) {
        for (final QueryHistory query : queryHistory) {
            if (query.getQueryId().equals(queryId)) {
                return query;
            }
        }
        return queryId == null ? null : anchors.get(queryId);
    }

    /**
     * Lets a query ID a former engine answered a logged statement with name the statement's replay, for the
     * time-travel points that name it: kept whatever {@link #forgetSession} forgets of the replay's sessions, so a
     * statement run after the restart reads at that point too.
     *
     * @param originalId the ID the statement first answered with
     * @param replayed   its replay's history, or null when none was recorded
     */
    public void anchor(final String originalId, final QueryHistory replayed) {
        if (originalId != null && replayed != null) {
            anchors.put(originalId, replayed);
        }
    }

    /**
     * The logged statement whose changes became visible last at or before a place in the order snapshots are taken
     * in: what a replay maps that place through, since the replay runs the statement again under another place.
     *
     * @param sequence the place
     * @return the statement, or null when no logged statement this engine ran or replayed was visible by then
     */
    public QueryHistory lastLoggedVisibleBy(final long sequence) {
        QueryHistory last = null;
        for (final QueryHistory query : queryHistory) {
            last = laterLogged(last, query, sequence);
        }
        // A former engine's statements count too: their replays, and those a restored state keeps.
        for (final QueryHistory query : anchors.values()) {
            last = laterLogged(last, query, sequence);
        }
        // So do the refreshes the log holds as what they published, whose statement it does not hold.
        for (final QueryHistory refresh : loggedRefreshes) {
            last = laterLogged(last, refresh, sequence);
        }
        return last;
    }

    /**
     * Notes a refresh of a dynamic table the write-ahead log holds as what it published, by this engine or by the
     * replay: a point between two logged statements is mapped through it as through one of them.
     *
     * @param id       the ID of its row of the refresh history, which is the same after a replay
     * @param sequence the place from which on the refresh is visible
     */
    public void noteLoggedRefresh(final String id, final long sequence) {
        final LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        loggedRefreshes.addLast(QueryHistory.restoredPoint(id, StatementKind.ALTER.name(), now, now, now, sequence,
            sequence, true, id));
        if (heldRefreshes.incrementAndGet() > maxHistorySize && loggedRefreshes.pollFirst() != null) {
            heldRefreshes.decrementAndGet();
        }
    }

    /**
     * The place a logged refresh is visible from (see {@link #noteLoggedRefresh}).
     *
     * @param id the ID it was noted by
     * @return the place, or -1 for an ID no refresh was noted by
     */
    public long loggedRefreshVisibleFrom(final String id) {
        for (final QueryHistory refresh : loggedRefreshes) {
            if (refresh.getQueryId().equals(id)) {
                return refresh.getVisibleSequence();
            }
        }
        return -1L;
    }

    /** The later of two logged statements visible by a place, the first kept where the second is no such statement. */
    private static QueryHistory laterLogged(final QueryHistory last, final QueryHistory query, final long sequence) {
        final long visible = query.getVisibleSequence();
        return query.isLogged() && visible >= 0 && visible <= sequence
            && (last == null || visible >= last.getVisibleSequence()) ? query : last;
    }

    /**
     * Every statement a time-travel point may name, by the query ID it answered with: those a former engine ran (see
     * {@link #anchor}) and this engine's ended ones, oldest first, at most as many as the history keeps, the newest
     * kept. It is what a restored state keeps of the history.
     *
     * @return the statements, by query ID
     */
    public Map<String, QueryHistory> pointsById() {
        final List<Map.Entry<String, QueryHistory>> former = new ArrayList<>(anchors.entrySet());
        Collections.sort(former, new Comparator<Map.Entry<String, QueryHistory>>() {
            @Override
            public int compare(final Map.Entry<String, QueryHistory> a, final Map.Entry<String, QueryHistory> b) {
                return a.getValue().getStartTime().compareTo(b.getValue().getStartTime());
            }
        });
        final List<QueryHistory> own = new ArrayList<>();
        for (final QueryHistory query : queryHistory) {
            if (query.getQueryId() != null && query.getEndTime() != null) {
                own.add(query);
            }
        }
        final Map<String, QueryHistory> points = new LinkedHashMap<>();
        final int room = Math.max(0, maxHistorySize - own.size());
        for (int i = Math.max(0, former.size() - room); i < former.size(); i++) {
            points.put(former.get(i).getKey(), former.get(i).getValue());
        }
        for (final QueryHistory query : own) {
            points.put(query.getQueryId(), query);
        }
        return points;
    }

    /**
     * Get history filtered by user
     */
    public List<QueryHistory> getHistoryByUser(final String user) {
        final List<QueryHistory> result = new ArrayList<>();
        for (final QueryHistory query : queryHistory) {
            if (user.equalsIgnoreCase(query.getUser())) {
                result.add(query);
            }
        }
        Collections.reverse(result);
        return result;
    }

    /**
     * Get history filtered by database
     */
    public List<QueryHistory> getHistoryByDatabase(final String database) {
        final List<QueryHistory> result = new ArrayList<>();
        for (final QueryHistory query : queryHistory) {
            if (database != null && database.equalsIgnoreCase(query.getDatabase())) {
                result.add(query);
            }
        }
        Collections.reverse(result);
        return result;
    }

    /**
     * Get history filtered by query type
     */
    public List<QueryHistory> getHistoryByQueryType(final String queryType) {
        final List<QueryHistory> result = new ArrayList<>();
        for (final QueryHistory query : queryHistory) {
            if (queryType.equalsIgnoreCase(query.getQueryType())) {
                result.add(query);
            }
        }
        Collections.reverse(result);
        return result;
    }

    /**
     * Get history filtered by status
     */
    public List<QueryHistory> getHistoryByStatus(final String status) {
        final List<QueryHistory> result = new ArrayList<>();
        for (final QueryHistory query : queryHistory) {
            if (status.equalsIgnoreCase(query.getStatus())) {
                result.add(query);
            }
        }
        Collections.reverse(result);
        return result;
    }

    /**
     * Clear all history
     */
    public void clear() {
        while (queryHistory.poll() != null) {
            held.decrementAndGet();
        }
    }

    /**
     * Forget every query one session ran: a session that is over and that no listing may show, as the replay of
     * the write-ahead log at startup is.
     *
     * @param sessionId the session's number
     */
    public void forgetSession(final long sessionId) {
        final Iterator<QueryHistory> queries = queryHistory.iterator();
        while (queries.hasNext()) {
            final QueryHistory query = queries.next();
            final Long ran = query.getSessionId();
            // Counted out only where this call took the row out: a statement that ends meanwhile may have dropped
            // it as the oldest, and counted it out itself.
            if (ran != null && ran.longValue() == sessionId && queryHistory.remove(query)) {
                held.decrementAndGet();
            }
        }
    }

    /**
     * Get current history size
     */
    public int size() {
        return queryHistory.size();
    }

    /**
     * Get the most recent query
     */
    public QueryHistory getLastQuery() {
        QueryHistory lastQuery = null;
        for (final QueryHistory query : queryHistory) {
            lastQuery = query;
        }
        return lastQuery;
    }
}
