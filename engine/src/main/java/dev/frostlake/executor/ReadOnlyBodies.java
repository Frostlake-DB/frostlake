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


package dev.frostlake.executor;

import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.DatabaseReads;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.metastore.model.Function;
import dev.frostlake.metastore.model.MaskingPolicy;
import dev.frostlake.metastore.model.MaterializedView;
import dev.frostlake.metastore.model.Procedure;
import dev.frostlake.metastore.model.RowAccessPolicy;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Stream;
import dev.frostlake.metastore.model.StreamSourceType;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.TableColumn;
import dev.frostlake.metastore.model.UdfLanguage;
import dev.frostlake.metastore.model.View;
import dev.frostlake.metastore.model.Volatility;
import dev.frostlake.security.SessionSettings;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Whether a request whose own text only reads (see {@link ReadOnlyRequest}) reaches a write through a body one of
 * its names stands for: a SQL function's, a SQL procedure's called in a FROM clause, a view's or a materialized
 * view's, and the masking and row access policies' of a table or view so named — each body followed through the
 * names it holds in turn. A body reaches a write as a request's text does: a NEXTVAL, a TO_QUERY, a system
 * function that acts on the server. A procedure written in another language may run anything, so naming one
 * reaches a write.
 *
 * <p>Every database and schema is searched for a name, so no resolution the request makes is missed: an object
 * of another schema that carries the name only costs the request the shared lock. The catalog is read under the
 * engine's shared lock, which holds it still.
 */
public final class ReadOnlyBodies {

    /** How many times a catalog was read through, in this JVM. */
    private static final AtomicLong READ = new AtomicLong();

    /** The texts each name stands for, by the name as the catalog keeps it. */
    private final Map<String, List<String>> bodies = new HashMap<>();

    /** The names of the procedures written in another language than SQL. */
    private final Set<String> foreign = new HashSet<>();

    /**
     * The names of the procedures whose handler runs alone for as long as it runs: those written in a language whose
     * handler may send its statements from threads the request is not told of, or reads the engine between them.
     */
    private final Set<String> handledAlone = new HashSet<>();

    /**
     * The names of the routines whose handler may act outside the engine, where nothing is undone or left out when a
     * statement is computed again: the functions written in another language than SQL and not declared IMMUTABLE,
     * and the procedures written in one.
     */
    private final Set<String> handlers = new HashSet<>();

    /** The names of the streams. */
    private final Set<String> streams = new HashSet<>();

    /** The names of the streams that read anything but a table they are bound to: a view, a stage, a dynamic table. */
    private final Set<String> derivedStreams = new HashSet<>();

    /** The texts each name stands for in each database, by the name as the catalog keeps it. */
    private final Map<String, Map<String, List<String>>> bodiesByDatabase = new HashMap<>();

    /** The databases that hold a policy. */
    private final Set<String> policyHomes = new HashSet<>();

    /** The databases each body names, found as they are asked for. */
    private final Map<String, Set<String>> namedInBodies = new ConcurrentHashMap<>();

    /** The catalog read. */
    private final Catalog catalog;

    /**
     * The tables by name, with the policies guarding what each name stands for: read apart from the rest, the
     * first time it is asked for, and again after a session made or dropped a temporary table of its own - which
     * changes nothing else that is read here (see {@link #tablesDropped}).
     */
    private volatile TableReading tables;

    /** How many times the tables were about to change, or had changed; guarded by {@link #tableState}. */
    private long tableChanges;

    private final Object tableState = new Object();

    /** Held by the request reading the tables for a reading to keep. */
    private final Object tableReading = new Object();

    /** The views, by name as the catalog keeps it. */
    private final Map<String, List<View>> viewsByName = new HashMap<>();

    /** The streams bound to a table, by name as the catalog keeps it. */
    private final Map<String, List<Stream>> tableStreamsByName = new HashMap<>();

    /** The bodies of the masking and row access policies, by the policy's name in upper case. */
    private final Map<String, List<String>> policies = new HashMap<>();

    /**
     * Reads the catalog; what is read is not changed afterwards, so requests may share it.
     *
     * @param catalog the catalog
     */
    ReadOnlyBodies(final Catalog catalog) {
        this.catalog = catalog;
        READ.incrementAndGet();
        for (final Database database : catalog.getAllDatabases()) {
            for (final Schema schema : database.getAllSchemas()) {
                read(schema, database.getName());
            }
        }
    }

    /**
     * How many times a catalog was read through so far, by every engine of this JVM: a count that moves little
     * while requests run tells that they share what was read.
     *
     * @return the count
     */
    public static long readCount() {
        return READ.get();
    }

    /**
     * The texts a name stands for: the bodies of the routines, views and materialized views of that name, and of
     * the policies guarding the tables, views and table streams of that name.
     *
     * @param name the name as the catalog keeps it
     * @return the texts, or null when the name stands for none
     */
    private List<String> bodiesNamed(final String name) {
        final List<String> own = bodies.get(name);
        if (policies.isEmpty()) {
            return own;
        }
        final List<String> guarding = guardingNamed(name);
        if (guarding.isEmpty()) {
            return own;
        }
        if (own == null) {
            return guarding;
        }
        final List<String> both = new ArrayList<>(own);
        both.addAll(guarding);
        return both;
    }

    /** The bodies of the policies guarding the tables, views and table streams of a name. */
    private List<String> guardingNamed(final String name) {
        final TableReading read = tables();
        List<String> guarding = read.guarding(name);
        if (guarding == null) {
            guarding = new ArrayList<>();
            final List<Table> named = read.named(name);
            if (named != null) {
                for (final Table table : named) {
                    guarded(guarding, table.getColumns(),
                        table.hasRowAccessPolicy() ? table.getRowAccessPolicyName() : null);
                }
            }
            final List<View> views = viewsByName.get(name);
            if (views != null) {
                for (final View view : views) {
                    guarded(guarding, view.getResolvedColumns(),
                        view.hasRowAccessPolicy() ? view.getRowAccessPolicyName() : null);
                }
            }
            // A table stream's rows are masked as its table's are, so its name stands for the same policies' bodies.
            final List<Stream> tableStreams = tableStreamsByName.get(name);
            if (tableStreams != null) {
                for (final Stream stream : tableStreams) {
                    final Table source = stream.getSourceTable();
                    if (source != null) {
                        guarded(guarding, source.getColumns(),
                            source.hasRowAccessPolicy() ? source.getRowAccessPolicyName() : null);
                    }
                }
            }
            read.keepGuarding(name, guarding);
        }
        return guarding;
    }

    /**
     * Whether a request judged to read by its own text reaches a write through the bodies its names stand for, a
     * session variable's name in {@code IDENTIFIER($v)} among them. A catalog that cannot be read through is taken to
     * write, so the request runs alone.
     *
     * @param catalog the catalog, held still by the engine's shared lock
     * @param sql     the request's text
     * @param session the settings of the session the request runs in, or null
     * @return true when a body the text reaches may write
     */
    public static boolean reachWrite(final Catalog catalog, final String sql, final SessionSettings session) {
        final ReadOnlyBodies read = standing(catalog, sql, session);
        if (read == null) {
            return true;
        }
        try {
            return read.reaches(sql, session);
        } catch (final RuntimeException unreadable) {
            return true;
        }
    }

    /**
     * Whether a request whose own text calls no SYSTEM$WAIT reaches one through the bodies its names stand for: a
     * view's query, a SQL function's body. A catalog that cannot be read through is taken to reach one.
     *
     * @param catalog the catalog, held still by the engine's shared lock
     * @param sql     the request's text
     * @param session the settings of the session the request runs in, or null
     * @return true when a body the text reaches may wait
     */
    public static boolean reachWait(final Catalog catalog, final String sql, final SessionSettings session) {
        final ReadOnlyBodies read = standing(catalog, sql, session);
        if (read == null) {
            return true;
        }
        try {
            return read.waits(sql, session);
        } catch (final RuntimeException unreadable) {
            return true;
        }
    }

    private boolean waits(final String sql, final SessionSettings session) {
        final Set<String> followed = new HashSet<>();
        final Deque<String> texts = new ArrayDeque<>();
        texts.add(sql);
        while (!texts.isEmpty()) {
            for (final String name : ReadOnlyRequest.names(texts.poll(), session)) {
                if (!followed.add(name)) {
                    continue;
                }
                final List<String> held = bodiesNamed(name);
                if (held != null) {
                    for (final String body : held) {
                        if (StatementsHoldingRows.callsWait(body)) {
                            return true;
                        }
                    }
                    texts.addAll(held);
                }
            }
        }
        return false;
    }

    /**
     * Whether a request's text itself names a stream, what its names stand for left unread. A catalog that cannot be read through is taken to name one.
     *
     * @param catalog the catalog, held still by the engine's shared lock
     * @param sql     the request's text
     * @param session the settings of the session the request runs in, or null
     * @return true when a name of the text is a stream's
     */
    public static boolean namesStream(final Catalog catalog, final String sql, final SessionSettings session) {
        final ReadOnlyBodies read = standing(catalog, sql, session);
        if (read == null) {
            return true;
        }
        try {
            final Set<String> streams = read.streams;
            if (streams.isEmpty()) {
                return false;
            }
            for (final String name : ReadOnlyRequest.names(sql, session)) {
                if (streams.contains(name)) {
                    return true;
                }
            }
            return false;
        } catch (final RuntimeException unreadable) {
            return true;
        }
    }

    /**
     * Whether a text names a stream, or reaches one through a body one of its names stands for: a view over a
     * stream. Inside an open transaction a read of a stream holds it, and a read that meets one another session holds
     * waits for it, which only a request that may give the engine up can do (see
     * {@code TableLockGate#requireStreamFree}). A catalog that cannot be read through is taken to hold one.
     *
     * @param catalog the catalog, held still by the engine's shared lock
     * @param sql     the text
     * @param session the settings of the session the text runs in, or null
     * @return true when the text reaches a stream
     */
    public static boolean reachesStream(final Catalog catalog, final String sql, final SessionSettings session) {
        final ReadOnlyBodies read = standing(catalog, sql, session);
        if (read == null) {
            return true;
        }
        try {
            return read.reachesOneOf(read.streams, sql, session);
        } catch (final RuntimeException unreadable) {
            return true;
        }
    }

    /**
     * Whether a text names, or reaches through a body, a stream a statement cannot read beside other sessions'
     * statements: one over a view, a stage or a dynamic table, whose rows are worked out from more than its change
     * records. A stream over a table lists its records, which count their changes (see {@code Stream#changeCount}).
     * A catalog that cannot be read through is taken to hold one.
     *
     * @param catalog the catalog, held still by the engine's shared lock
     * @param sql     the text
     * @param session the settings of the session the text runs in, or null
     * @return true when the text reaches such a stream
     */
    public static boolean reachesDerivedStream(final Catalog catalog, final String sql,
                                               final SessionSettings session) {
        final ReadOnlyBodies read = standing(catalog, sql, session);
        if (read == null) {
            return true;
        }
        try {
            return read.reachesOneOf(read.derivedStreams, sql, session);
        } catch (final RuntimeException unreadable) {
            return true;
        }
    }

    /**
     * Whether a text calls, or reaches through a body one of its names stands for - a SQL function's or procedure's,
     * a view's, a policy's - a handler that may act outside the engine: a function written in Java, JavaScript,
     * Python or Scala that is not declared IMMUTABLE, or a procedure written in one of them. What such a handler
     * wrote, sent or counted is not taken back when the statement that called it is computed again, so a statement
     * that reaches one is computed once, holding what keeps the rows it reads still (see
     * {@link ParallelReadRequest}, {@link ParallelDmlRequest}). Every routine of the name counts, whichever
     * the statement resolves. A catalog that cannot be read through is taken to hold such a handler.
     *
     * @param catalog the catalog, held still by the engine's shared lock
     * @param sql     the text
     * @param session the settings of the session the text runs in, or null
     * @return true when the text reaches such a handler
     */
    public static boolean reachesHandler(final Catalog catalog, final String sql, final SessionSettings session) {
        final ReadOnlyBodies read = standing(catalog, sql, session);
        if (read == null) {
            return true;
        }
        try {
            return read.reachesOneOf(read.handlers, sql, session);
        } catch (final RuntimeException unreadable) {
            return true;
        }
    }

    /**
     * The catalog's bodies as a request judges a text by them: every database that holds a body the text reaches, or
     * that such a body names, is shared by the request first, so that none of those bodies changes between the
     * judgement and the request's own reading of it.
     *
     * @param catalog the catalog, held still by the engine's shared lock but for the databases the request shares not
     * @param sql     the text
     * @param session the settings of the session the text runs in, or null
     * @return the bodies, or null where the catalog cannot be read through
     */
    private static ReadOnlyBodies standing(final Catalog catalog, final String sql, final SessionSettings session) {
        final Set<String> shared = new HashSet<>();
        while (true) {
            final ReadOnlyBodies read;
            final Set<String> reached;
            try {
                read = CatalogReadings.bodiesOf(catalog);
                if (!DatabaseReads.shares()) {
                    return read;
                }
                reached = read.databasesReached(sql, session);
            } catch (final RuntimeException unreadable) {
                return null;
            }
            boolean more = false;
            for (final String database : reached) {
                if (shared.add(database)) {
                    DatabaseReads.reading(database);
                    more = true;
                }
            }
            if (!more) {
                return read;
            }
        }
    }

    /**
     * The databases the bodies a text reaches are kept in or name, as far as the request can tell from the databases
     * it holds: a body of one it does not hold is followed once its database is shared, not for its name alone, which
     * another database's object may bear as well.
     */
    private Set<String> databasesReached(final String sql, final SessionSettings session) {
        final Set<String> reached = new HashSet<>(ReadOnlyRequest.databasesInValues(sql, session));
        if (bodiesByDatabase.isEmpty() && policies.isEmpty()) {
            return reached;
        }
        final Set<String> followed = new HashSet<>();
        final Deque<String> texts = new ArrayDeque<>();
        texts.add(sql);
        while (!texts.isEmpty()) {
            for (final String name : ReadOnlyRequest.names(texts.poll(), session)) {
                if (!followed.add(name)) {
                    continue;
                }
                final Map<String, List<String>> kept = bodiesByDatabase.get(name);
                if (kept != null) {
                    for (final Map.Entry<String, List<String>> in : kept.entrySet()) {
                        if (DatabaseReads.holds(in.getKey())) {
                            follow(in.getValue(), texts, reached);
                        }
                    }
                }
                final List<String> guarding = policies.isEmpty() ? null : guardingNamed(name);
                if (guarding != null && !guarding.isEmpty()) {
                    reached.addAll(policyHomes);
                    follow(guarding, texts, reached);
                }
            }
        }
        return reached;
    }

    private void follow(final List<String> held, final Deque<String> texts, final Set<String> reached) {
        for (final String body : held) {
            reached.addAll(databasesNamedIn(body));
            texts.add(body);
        }
    }

    private Set<String> databasesNamedIn(final String body) {
        Set<String> named = namedInBodies.get(body);
        if (named == null) {
            named = DatabaseLocalStatements.databasesNamed(body);
            namedInBodies.put(body, named);
        }
        return named;
    }

    private boolean reachesOneOf(final Set<String> named, final String sql, final SessionSettings session) {
        if (named.isEmpty()) {
            return false;
        }
        final Set<String> followed = new HashSet<>();
        final Deque<String> texts = new ArrayDeque<>();
        texts.add(sql);
        while (!texts.isEmpty()) {
            for (final String name : ReadOnlyRequest.names(texts.poll(), session)) {
                if (!followed.add(name)) {
                    continue;
                }
                if (named.contains(name)) {
                    return true;
                }
                final List<String> held = bodiesNamed(name);
                if (held != null) {
                    texts.addAll(held);
                }
            }
        }
        return false;
    }

    /**
     * Whether a text names a procedure whose handler runs alone: one written in Java or Scala. A JavaScript or a
     * Python handler runs on the thread of the request and reaches the engine only through the statements it sends,
     * each of which takes what it needs as a SQL procedure's does; a Python handler that starts a thread has its
     * request take the engine alone from there on (see {@code ScriptedRequest#aloneFromHere}). A catalog that cannot be read through is taken to
     * hold such a procedure.
     *
     * @param catalog the catalog, held still by the engine's shared lock
     * @param sql     the text
     * @param session the settings of the session the text runs in, or null
     * @return true when a name of the text is such a procedure's
     */
    public static boolean namesProcedureHandledAlone(final Catalog catalog, final String sql,
                                                final SessionSettings session) {
        final ReadOnlyBodies read = standing(catalog, sql, session);
        if (read == null) {
            return true;
        }
        try {
            for (final String name : ReadOnlyRequest.names(sql, session)) {
                if (read.handledAlone.contains(name)) {
                    return true;
                }
            }
            return false;
        } catch (final RuntimeException unreadable) {
            return true;
        }
    }

    /**
     * Whether running a text leaves the catalog as it is unless a statement it reaches says otherwise as it begins:
     * neither the text nor a body it reaches calls a system function that acts or a TO_QUERY, and none of its names
     * is a procedure's written in another language than SQL, whose handler may send statements from threads the
     * request does not see. A SQL procedure's statements each begin on the request's thread. A catalog that cannot
     * be read through is taken to be changed.
     *
     * @param catalog the catalog, held still by the engine's shared lock
     * @param sql     the text
     * @param session the settings of the session the text runs in, or null
     * @return true when nothing the text reaches changes the catalog unseen
     */
    public static boolean keepsCatalog(final Catalog catalog, final String sql, final SessionSettings session) {
        final ReadOnlyBodies read = standing(catalog, sql, session);
        if (read == null) {
            return false;
        }
        try {
            return read.keeps(sql, session, true);
        } catch (final RuntimeException unreadable) {
            return false;
        }
    }

    /**
     * {@link #keepsCatalog} for a statement whose own TO_QUERY calls are left out of the judgement: each text
     * they run is looked at as it is run (see {@link EngineDemand}). A TO_QUERY in a body the statement reaches
     * counts as before.
     *
     * @param catalog the catalog
     * @param sql     the statement's text
     * @param session the settings of the session the text runs in, or null
     * @return true when nothing the text reaches but its own TO_QUERY texts changes the catalog unseen
     */
    static boolean keepsCatalogBesideQueryTexts(final Catalog catalog, final String sql,
                                                final SessionSettings session) {
        final ReadOnlyBodies read = standing(catalog, sql, session);
        if (read == null) {
            return false;
        }
        try {
            return read.keeps(sql, session, false);
        } catch (final RuntimeException unreadable) {
            return false;
        }
    }

    private boolean keeps(final String sql, final SessionSettings session, final boolean queryTexts) {
        final Set<String> followed = new HashSet<>();
        final Deque<String> texts = new ArrayDeque<>();
        texts.add(sql);
        boolean own = true;
        while (!texts.isEmpty()) {
            final String text = texts.poll();
            if (ReadOnlyRequest.tokenRefusal(text, false, queryTexts || !own) != null) {
                return false;
            }
            own = false;
            for (final String name : ReadOnlyRequest.names(text, session)) {
                if (!followed.add(name)) {
                    continue;
                }
                if (foreign.contains(name)) {
                    return false;
                }
                final List<String> held = bodiesNamed(name);
                if (held != null) {
                    texts.addAll(held);
                }
            }
        }
        return true;
    }

    private boolean reaches(final String sql, final SessionSettings session) {
        if (bodies.isEmpty() && foreign.isEmpty() && policies.isEmpty()) {
            return false;
        }
        final Set<String> followed = new HashSet<>();
        final Deque<String> texts = new ArrayDeque<>();
        texts.add(sql);
        boolean own = true;
        while (!texts.isEmpty()) {
            final String text = texts.poll();
            // The request's own text was judged already; each body it reaches is judged as it is reached.
            if (!own && ReadOnlyRequest.tokenRefusal(text) != null) {
                return true;
            }
            own = false;
            for (final String name : ReadOnlyRequest.names(text, session)) {
                if (!followed.add(name)) {
                    continue;
                }
                if (foreign.contains(name)) {
                    return true;
                }
                final List<String> held = bodiesNamed(name);
                if (held != null) {
                    texts.addAll(held);
                }
            }
        }
        return false;
    }

    /** The tables as they are now: read on the first call, and again after {@link #tablesDropped}. */
    private TableReading tables() {
        TableReading read = tables;
        if (read == null) {
            // One request reads for all that wait.
            synchronized (tableReading) {
                read = tables;
                if (read == null) {
                    final long begunAt;
                    synchronized (tableState) {
                        begunAt = tableChanges;
                    }
                    read = new TableReading(catalog);
                    synchronized (tableState) {
                        if (tableChanges == begunAt) {
                            tables = read;
                        }
                    }
                }
            }
        }
        return read;
    }

    /**
     * A session is about to make or drop a temporary table of its own, or has: the tables read may not hold. Said
     * before the change and after it, so tables read while it was made are not kept either. Nothing else that was
     * read moves with such a table - it carries no policy, default or tag, and no other session reaches it.
     */
    void tablesDropped() {
        synchronized (tableState) {
            tableChanges++;
            tables = null;
        }
    }

    /** Takes in a schema's routines, views and policies, and the tables and views a policy may guard. */
    private void read(final Schema schema, final String database) {
        for (final Function function : schema.allFunctions()) {
            if (function.getUdfLanguage() == UdfLanguage.SQL) {
                if (function.getBody() != null) {
                    addBody(database, function.getName(), function.getBody());
                }
            } else if (!Volatility.IMMUTABLE.name().equals(function.getVolatility())) {
                // One declared IMMUTABLE is taken at its author's word: called again, it does and answers the same.
                handlers.add(function.getName());
            }
        }
        for (final Procedure procedure : schema.allProcedures()) {
            if (procedure.getUdfLanguage() != UdfLanguage.SQL) {
                foreign.add(procedure.getName());
                handlers.add(procedure.getName());
                if (procedure.getUdfLanguage() != UdfLanguage.JAVASCRIPT
                        && procedure.getUdfLanguage() != UdfLanguage.PYTHON) {
                    handledAlone.add(procedure.getName());
                }
            } else if (procedure.getBody() != null) {
                addBody(database, procedure.getName(), procedure.getBody());
            }
        }
        for (final View view : schema.allViews()) {
            if (view.getDefinition() != null) {
                addBody(database, view.getName(), view.getDefinition());
            }
            add(viewsByName, view.getName(), view);
        }
        for (final MaterializedView view : schema.getMaterializedViews()) {
            if (view.getDefinition() != null) {
                addBody(database, view.getName(), view.getDefinition());
            }
        }
        if (!schema.getMaskingPolicies().isEmpty() || !schema.getRowAccessPolicies().isEmpty()) {
            policyHomes.add(database);
        }
        for (final MaskingPolicy policy : schema.getMaskingPolicies()) {
            if (policy.getBody() != null) {
                add(policies, policy.getName().toUpperCase(Locale.ROOT), policy.getBody());
            }
        }
        for (final RowAccessPolicy policy : schema.getRowAccessPolicies()) {
            if (policy.getBody() != null) {
                add(policies, policy.getName().toUpperCase(Locale.ROOT), policy.getBody());
            }
        }
        for (final Stream stream : schema.getStreams()) {
            streams.add(stream.getName());
            if (stream.getSourceType() != StreamSourceType.TABLE || stream.getSourceTable() == null) {
                // One not bound to its table yet is taken as derived: which policies guard its rows is not known.
                derivedStreams.add(stream.getName());
            } else {
                add(tableStreamsByName, stream.getName(), stream);
            }
        }
    }

    /**
     * The tables of a name, in whichever schema.
     *
     * @param catalog the catalog, held still by the engine's shared lock
     * @param name    the name as the catalog keeps it
     * @return the tables, or an empty list
     */
    static List<Table> tablesNamed(final Catalog catalog, final String name) {
        final List<Table> held = CatalogReadings.bodiesOf(catalog).tables().named(name);
        return held != null ? held : Collections.<Table>emptyList();
    }

    /** Takes in the bodies of the policies guarding a table's or a view's columns and rows. */
    private void guarded(final List<String> into, final List<TableColumn> columns, final String rowPolicy) {
        if (columns != null) {
            for (final TableColumn column : columns) {
                if (column.hasMaskingPolicy()) {
                    addPolicy(into, column.getMaskingPolicyName());
                }
            }
        }
        if (rowPolicy != null) {
            addPolicy(into, rowPolicy);
        }
    }

    /** The bodies of the policies a stored policy name may stand for. */
    private void addPolicy(final List<String> into, final String stored) {
        final String[] parts = SqlIdentifiers.canonicalTextParts(stored);
        final List<String> held = policies.get(parts[parts.length - 1].toUpperCase(Locale.ROOT));
        if (held != null) {
            into.addAll(held);
        }
    }

    private void addBody(final String database, final String name, final String body) {
        add(bodies, name, body);
        Map<String, List<String>> kept = bodiesByDatabase.get(name);
        if (kept == null) {
            kept = new HashMap<>();
            bodiesByDatabase.put(name, kept);
        }
        add(kept, database, body);
    }

    private static <T> void add(final Map<String, List<T>> into, final String name, final T value) {
        List<T> held = into.get(name);
        if (held == null) {
            held = new ArrayList<>();
            into.put(name, held);
        }
        held.add(value);
    }
}
