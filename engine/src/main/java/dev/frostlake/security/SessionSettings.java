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

package dev.frostlake.security;

import dev.frostlake.metastore.model.User;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One session's ALTER SESSION parameters and SET variables. A session starts from a new session's settings —
 * every parameter at its default, MULTI_STATEMENT_COUNT at 1, no variable — and nothing another session sets
 * reaches it: live, a TIMEZONE, a QUERY_TAG, a TIMESTAMP_TYPE_MAPPING or a variable one connection sets is
 * invisible to another, which still reads the default and refuses {@code $v} as a variable that does not exist.
 */
public final class SessionSettings {

    /**
     * The smallest and the largest SIXTEEN-digit number. Live numbers every session with a 16-digit id —
     * {@code CURRENT_SESSION()} answers e.g. 1169029968573758, and two sessions opened moments apart get ids a
     * few thousand apart — so the engine hands out consecutive 16-digit numbers from a random start.
     */
    private static final long SMALLEST_SESSION_NUMBER = 1_000_000_000_000_000L;
    private static final long LARGEST_FIRST_SESSION_NUMBER = 9_000_000_000_000_000L;
    private static final AtomicLong NEXT_SESSION_NUMBER = new AtomicLong(
        ThreadLocalRandom.current().nextLong(SMALLEST_SESSION_NUMBER, LARGEST_FIRST_SESSION_NUMBER));

    /**
     * The parameters ALTER SESSION set. The session's own statements read and write them one request at a time; what
     * renders a request's answer reads them after the request, beside the session's next one, so every read and
     * write goes through the map's own lock and a walk over it holds that lock (see {@link #setParameters}).
     */
    private final Map<String, Object> parameters = Collections.synchronizedMap(new HashMap<String, Object>());
    private final Map<String, Object> variables = new LinkedHashMap<String, Object>();
    /**
     * The variables a SET gave a DECFLOAT, by upper-case name. Their values are decimals, which carry no type of
     * their own: the variable is DECFLOAT on the account, typed and spelled as one (see SessionContext).
     */
    private final Set<String> decfloatVariables = new HashSet<String>();
    /**
     * The precision a SET gave each time or timestamp variable, by upper-case name. Its value, a time of day or an
     * instant, does not tell the precision of the type it was set from, which the variable keeps (see
     * SessionContext).
     */
    private final Map<String, Integer> variablePrecisions = new HashMap<String, Integer>();
    /** The session's number: what CURRENT_SESSION() answers and every listing that names a session shows. */
    private final long sessionNumber = NEXT_SESSION_NUMBER.getAndIncrement();
    /** The SQL text of the statement this session is running, what CURRENT_STATEMENT() answers. */
    private volatile String currentStatement;
    /** The public id of this session's last committed or rolled-back transaction, for LAST_TRANSACTION(). */
    private volatile String lastTransactionId;
    /** The session's own roles once it has set any; null while it still takes the engine's. */
    private volatile SessionRoles roles;
    /** The user who signed in to the session; null for a session nobody signed in to, which runs as the engine's. */
    private volatile String user;

    /** How many of the engine's renames of roles and users the session has followed; -1 before its first statement. */
    private volatile int renamesFollowed = -1;

    /** The sign-in the session began with, or null for one nobody signed in to. */
    private volatile SignIn signIn;
    /** Whether SYSTEM$ABORT_SESSION ended the session: what it runs now ends, and it runs nothing more. */
    private volatile boolean aborted;
    /** The JSON_INDENT the session's values are laid out at while it sets none; null for the engine's own width. */
    private volatile Integer defaultJsonIndent;

    /** A new session's settings. */
    public SessionSettings() {
        reset();
    }

    /**
     * The number of the session these settings belong to, fixed for the session's life: a {@code reset()}
     * returns the parameters and variables to a new session's, but the session stays the same session.
     *
     * @return the session's 16-digit number
     */
    /** The session's own roles, or null while it takes the engine's (see {@link SessionContext#getCurrentRole}). */
    public SessionRoles getRoles() {
        return roles;
    }

    /**
     * The user who signed in to the session, whom its statements run as.
     *
     * @return the user's own name, or null for a session nobody signed in to
     */
    public String getUser() {
        return user;
    }

    /** How many of the engine's renames of roles and users the session has followed; -1 before its first statement. */
    int getRenamesFollowed() {
        return renamesFollowed;
    }

    /** Notes that the session has followed the first {@code count} of the engine's renames of roles and users. */
    void setRenamesFollowed(final int count) {
        this.renamesFollowed = count;
    }

    /**
     * Makes a user the one the session's statements run as, for the session's life: a reset of its settings keeps
     * the user.
     *
     * @param user the user's own name, as the catalog keeps it
     */
    public void setUser(final String user) {
        this.user = user;
    }

    /**
     * Record the user who signed in to the session.
     *
     * @param signedIn the user
     */
    public void signIn(final User signedIn) {
        this.signIn = new SignIn(signedIn);
        this.user = signedIn.getName();
    }

    /** The sign-in the session began with, or null for one nobody signed in to. */
    public SignIn getSignIn() {
        return signIn;
    }

    /** Give the session roles of its own. */
    public void setRoles(final SessionRoles roles) {
        this.roles = roles;
    }

    /** Marks the session aborted (see SYSTEM$ABORT_SESSION); a statement it is waiting in ends. */
    public void markAborted() {
        aborted = true;
    }

    /** Whether the session was aborted. */
    public boolean isAborted() {
        return aborted;
    }

    /**
     * The JSON_INDENT this session's semi-structured values are laid out at while it sets none - a front end answering
     * a client that expects the account's default width gives its sessions that width - or null for the engine's own
     * (see {@link dev.frostlake.values.VariantJsonFormat#DEFAULT_INDENT}). It lasts for the session's life.
     *
     * @return the width, or null
     */
    public Integer getDefaultJsonIndent() {
        return defaultJsonIndent;
    }

    /**
     * Sets the JSON_INDENT this session's values are laid out at while it sets none (see
     * {@link #getDefaultJsonIndent}).
     *
     * @param defaultJsonIndent the width, or null for the engine's own
     */
    public void setDefaultJsonIndent(final Integer defaultJsonIndent) {
        this.defaultJsonIndent = defaultJsonIndent;
    }

    public long getSessionNumber() {
        return sessionNumber;
    }

    /** The statement this session is running now; each session has its own. */
    public String getCurrentStatement() {
        return currentStatement;
    }

    public void setCurrentStatement(final String currentStatement) {
        this.currentStatement = currentStatement;
    }

    /**
     * The id of THIS session's last completed transaction — never another session's, so a session that has
     * not yet ended one answers NULL however many other sessions have.
     */
    public String getLastTransactionId() {
        return lastTransactionId;
    }

    public void setLastTransactionId(final String lastTransactionId) {
        this.lastTransactionId = lastTransactionId;
    }

    /**
     * The parameters ALTER SESSION set, by upper-case name: each read and write is whole beside another thread's; a
     * walk over them is, too, only while it holds the map's own lock.
     */
    Map<String, Object> parameters() {
        return parameters;
    }

    /**
     * The parameters ALTER SESSION set, by upper-case name, as they were set: a copy, for a reader outside the session.
     *
     * @return the parameters
     */
    public Map<String, Object> setParameters() {
        synchronized (parameters) {
            return new HashMap<String, Object>(parameters);
        }
    }

    /**
     * A parameter ALTER SESSION set, as it was set, or null when the session has not set it.
     *
     * @param name the parameter's name, in any case
     * @return its value, or null
     */
    public Object getParameter(final String name) {
        return name == null ? null : parameters.get(name.toUpperCase(Locale.ROOT));
    }

    /**
     * Whether the session has set CLIENT_RESULT_COLUMN_CASE_INSENSITIVE to TRUE, under which a driver matches a column
     * label ignoring case.
     *
     * @return whether it is set TRUE
     */
    public boolean resultColumnsCaseInsensitive() {
        final Object value = getParameter("CLIENT_RESULT_COLUMN_CASE_INSENSITIVE");
        return value instanceof Boolean ? ((Boolean) value).booleanValue()
            : value != null && "TRUE".equalsIgnoreCase(value.toString().trim());
    }

    /** The variables SET defined, by upper-case name, in the order they were defined. */
    Map<String, Object> variables() {
        return variables;
    }

    /**
     * A session variable's value as SET defined it, read where the session is not the one bound to the thread.
     *
     * @param name the variable's name, in any case
     * @return the value, or null where SET defined none of the name
     */
    public Object variable(final String name) {
        return name == null ? null : variables.get(name.toUpperCase(Locale.ROOT));
    }

    /** The variables a SET gave a DECFLOAT, by upper-case name. */
    Set<String> decfloatVariables() {
        return decfloatVariables;
    }

    /** The precision a SET gave each time or timestamp variable, by upper-case name. */
    Map<String, Integer> variablePrecisions() {
        return variablePrecisions;
    }

    /** Back to a new session's settings. */
    void reset() {
        synchronized (parameters) {
            parameters.clear();
            parameters.put("MULTI_STATEMENT_COUNT", 1);
        }
        variables.clear();
        decfloatVariables.clear();
        variablePrecisions.clear();
        roles = null;
    }
}
