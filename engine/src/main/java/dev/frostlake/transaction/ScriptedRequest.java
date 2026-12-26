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
package dev.frostlake.transaction;

import dev.frostlake.executor.CatalogReadings;
import dev.frostlake.storage.RowsLocked;
import dev.frostlake.storage.StatementReadSet;

import java.util.Collections;
import java.util.Set;

/**
 * A request that runs a block or a procedure beside other sessions' requests. It shares the engine as a query does,
 * and each statement it runs takes what that statement needs, when it begins: a query reads on, without holding
 * the data where it reaches nothing but tables' rows (see {@link OptimisticRead}); a DML statement
 * that reaches nothing but tables' rows computes its changes beside other sessions' statements and takes the data
 * alone to apply them (see {@link OptimisticWrite}); a CREATE TABLE … AS SELECT reads until it has its rows and
 * takes the engine alone to store them, or its data alone where the table is its session's own temporary one; a
 * DML statement of an open transaction computes the same way and leaves its changes in the transaction, whose
 * COMMIT applies them holding the data alone; anything else takes the engine alone. A statement that ran alone
 * lets the engine go as it ends, or as its transaction commits where it left one open, so its commit runs alone
 * too. Between two statements the request rests: it shares the engine, so the catalog stands still, and holds none
 * of its data, so a statement of another session that takes the data alone waits for the statements that hold it
 * at that moment and not for a whole procedure; what the request's own logic reads of tables' rows between two
 * statements takes the data as it is reached ({@link #readsRows}). There too it lets a waiting request take the
 * engine alone.
 *
 * <p>Only the outermost statement that is no block decides: what a query or a DML statement runs inside itself - a
 * function's body - runs under what that statement took.
 */
public final class ScriptedRequest {

    private static final ThreadLocal<ScriptedRequest> REQUESTS = new ThreadLocal<ScriptedRequest>();

    private final ScriptedLocks locks;

    /** How deep the thread is in statements that are no blocks: only the outermost took anything. */
    private int leafDepth;

    /** How deep the thread is in statements that run alone as a whole. */
    private int aloneDepth;

    /** Whether the statement running alone leaves the catalog as it is, as far as the statements it reached say. */
    private boolean overRows;

    /** Whether a statement reached inside one that ran alone over rows may have changed the catalog. */
    private boolean catalogTouched;

    /** Whether the request holds nothing while a handler runs between two of its statements (see {@link #park}). */
    private boolean parked;

    /** Whether a DML statement computes, or has computed and not yet committed. */
    private boolean computing;

    /** Whether the statement running is a query that reads without holding the data. */
    private boolean readingBeside;

    /** Whether the statement running has rows to compute before it takes the engine alone to store them. */
    private boolean publishPending;

    /** Whether the statement running took the engine alone to store the rows it computed. */
    private boolean published;

    /** Whether the statement running took the data alone, the engine shared, to store the rows it computed. */
    private boolean publishedBeside;

    /**
     * Whether a statement took the data alone for itself and what it changed is not committed yet: the data stays
     * with the request past the statement's end, to the commit that follows it - its own, where its session
     * commits each statement - or to the request's next statement inside a transaction that goes on.
     */
    private boolean holdingData;

    /** Whether the statement running holds the data alone while it computes the rows it stores (and after). */
    private boolean publishesHolding;

    /** Whether the statement running computes the rows it stores without holding the data. */
    private boolean publishesBeside;

    /** How deep the request is in statements that run alone before it runs any: 1 for a run (see {@link #beginRun}). */
    private final int aloneFrom;

    private ScriptedRequest(final ScriptedLocks locks, final int aloneFrom) {
        this.locks = locks;
        this.aloneFrom = aloneFrom;
        this.aloneDepth = aloneFrom;
    }

    /**
     * The request running on this thread runs its statements beside other sessions' requests.
     *
     * @param locks its holds on the engine; it reads to begin with
     */
    public static void begin(final ScriptedLocks locks) {
        REQUESTS.set(new ScriptedRequest(locks, 0));
    }

    /**
     * A task's run or an alert's evaluation begins on this thread, which holds the engine alone for all of it: its
     * statements are told apart as a block's are, each its own for the write-ahead log, and take nothing.
     *
     * @return the request the run began in, for {@link #endRun}, or null
     */
    public static ScriptedRequest beginRun() {
        final ScriptedRequest displaced = REQUESTS.get();
        REQUESTS.set(new ScriptedRequest(new HeldForRun(), 1));
        return displaced;
    }

    /**
     * Whether the calling thread runs a task's run or an alert's evaluation, whose statements need nothing of the
     * engine.
     *
     * @return true inside such a run
     */
    public static boolean runs() {
        final ScriptedRequest request = REQUESTS.get();
        return request != null && request.aloneFrom > 0;
    }

    /**
     * The run {@link #beginRun} began has ended.
     *
     * @param displaced what {@link #beginRun} answered
     */
    public static void endRun(final ScriptedRequest displaced) {
        if (displaced == null) {
            REQUESTS.remove();
        } else {
            REQUESTS.set(displaced);
        }
    }

    /** The request running on this thread has ended; its front end lets go of whatever it holds. */
    public static void end() {
        final ScriptedRequest request = REQUESTS.get();
        if (request != null && request.computing) {
            OptimisticWrite.end();
        }
        if (request != null && request.readingBeside) {
            OptimisticRead.end();
        }
        if (request != null && request.publishesBeside) {
            StatementReadSet.end();
        }
        REQUESTS.remove();
    }

    /**
     * Whether the request running on this thread runs its statements beside other sessions' requests.
     *
     * @return true inside such a request
     */
    public static boolean active() {
        return REQUESTS.get() != null;
    }

    /**
     * Whether the calling thread runs a request of this kind and is inside no statement that takes anything of
     * the engine for itself: in the block, or in a procedure whose statements are judged each as it begins.
     *
     * @return true where the statements to come are the request's own
     */
    public static boolean carrying() {
        final ScriptedRequest request = REQUESTS.get();
        return request != null && request.leafDepth == 0 && request.aloneDepth == request.aloneFrom;
    }

    /**
     * Whether the statement that last began on this thread is one the request runs for itself, not one a statement
     * of it runs in turn: a statement of the block or the procedure, or the one a handler sends, rather than a body
     * a query reaches or a statement a procedure that runs alone sends.
     *
     * @return true inside such a statement and nothing deeper
     */
    public static boolean outermostLeaf() {
        final ScriptedRequest request = REQUESTS.get();
        return request != null && request.leafDepth == 1;
    }

    /**
     * A block is between two of its statements. One that the block runs itself, an assignment or a loop's turn, begins
     * nothing of the request's: here the request lets go of the data it came to hold for what the last one read, and
     * lets a request that waits for the engine in. Nothing inside a statement that took something of the engine for
     * itself.
     */
    public static void betweenStatements() {
        final ScriptedRequest request = REQUESTS.get();
        if (request != null && !request.parked && request.leafDepth == 0 && request.aloneDepth == 0) {
            request.rested();
            request.locks.yieldToWaiting();
        }
    }

    /**
     * The calling thread reads a table's rows. A request that rests between two statements holds the data still
     * from here on, as a query does, until the block's next statement: what a block's own logic reads outside the
     * statements it sends is read whole. Nothing for a statement that reads or computes without the data, which
     * looks afterwards whether what it read stood.
     */
    public static void readsRows() {
        final ScriptedRequest request = REQUESTS.get();
        if (request != null && !request.parked) {
            request.locks.readsRows();
        }
    }

    /** Lets the data go where the request only reads, and is inside no statement that may still need it. */
    private void rested() {
        if (!computing && !publishPending && !locks.holdsDataAlone()) {
            locks.rest();
        }
    }

    /**
     * A statement begins: the request takes what it needs.
     *
     * @param step what the statement needs
     * @return what to hand to {@link #leave} when the statement ends, or null outside such a request
     */
    public static ScriptedStep enter(final ScriptedStep step) {
        return enter(step, false);
    }

    /**
     * {@link #enter(ScriptedStep)} for a statement of which it is known whether it leaves the catalog as it is.
     *
     * @param step         what the statement needs
     * @param keepsCatalog whether a statement that runs alone leaves the catalog as it is, so that what the
     *                     engine's requests have read of the catalog holds on while it runs and after it
     * @return what to hand to {@link #leave} when the statement ends, or null outside such a request
     */
    public static ScriptedStep enter(final ScriptedStep step, final boolean keepsCatalog) {
        return enter(step, keepsCatalog, null);
    }

    /**
     * {@link #enter(ScriptedStep, boolean)} for a statement of which the database it changes is known.
     *
     * @param step         what the statement needs
     * @param keepsCatalog whether a statement that runs alone leaves the catalog as it is
     * @param database     the database a statement that needs one database alone changes, or null
     * @return what to hand to {@link #leave} when the statement ends, or null outside such a request
     */
    public static ScriptedStep enter(final ScriptedStep step, final boolean keepsCatalog, final String database) {
        return enter(step, keepsCatalog, database, null);
    }

    /**
     * {@link #enter(ScriptedStep, boolean, String)} for a statement that ends a transaction, of which it can be
     * told which tables' rows the end changes: it holds those rows rather than all of the data.
     *
     * @param step         what the statement needs
     * @param keepsCatalog whether a statement that runs alone leaves the catalog as it is
     * @param database     the database a statement that needs one database alone changes, or null
     * @param rows         what tells the tables a statement that ends a transaction changes, or null
     * @return what to hand to {@link #leave} when the statement ends, or null outside such a request
     */
    public static ScriptedStep enter(final ScriptedStep step, final boolean keepsCatalog, final String database,
                                     final RowsToHold rows) {
        final ScriptedRequest request = REQUESTS.get();
        if (request == null) {
            return null;
        }
        // A statement that reaches here from a parked request was sent some way that did not say so: it reads on.
        request.unpark();
        // A statement that needs a database alone and names none takes the engine, as it did before.
        final ScriptedStep needs = step == ScriptedStep.ALONE_IN_DATABASE && database == null
            ? ScriptedStep.ALONE : step;
        return request.entered(needs, keepsCatalog, database, rows);
    }

    /**
     * The request's handler is about to run code of its own - Python between two statements - which reaches the
     * engine through the statements it sends and nothing else: the request lets go of everything, so that no
     * other session's statement waits for the handler to compute. It rests again as the handler sends a statement
     * ({@link #resume}). Nothing inside a statement, or where the request holds more than a read: a statement that
     * ran alone and left a transaction open, or changes not yet committed.
     *
     * @return whether the request is parked now, to be handed to {@link #parkAgain}
     */
    public static boolean park() {
        final ScriptedRequest request = REQUESTS.get();
        if (request == null || request.parked || request.leafDepth != 0 || request.aloneDepth != 0
                || request.computing || request.publishPending) {
            return false;
        }
        request.parked = request.locks.park();
        return request.parked;
    }

    /**
     * The handler sends a statement, or reads the engine itself, or has ended: the request rests again.
     *
     * @return whether the request was parked, to be handed to {@link #parkAgain} once the statement is over
     */
    public static boolean resume() {
        final ScriptedRequest request = REQUESTS.get();
        if (request == null || !request.parked) {
            return false;
        }
        request.unpark();
        return true;
    }

    /**
     * The statement {@link #resume} made room for is over: the request lets go again where it was parked before,
     * and where it still only reads.
     *
     * @param wasParked what {@link #resume} answered
     */
    public static void parkAgain(final boolean wasParked) {
        if (wasParked) {
            park();
        }
    }

    /**
     * Lets go of everything while the calling thread waits for something no engine lock guards - an interpreter
     * another statement runs on - where {@link #park} would: between two statements of a request that only reads
     * or rests. The thread reads nothing of the engine until it calls {@link #resume}.
     *
     * @return whether the request holds nothing now; false where it has to keep what it holds, or runs none
     */
    public static boolean parkToWait() {
        return park();
    }

    private void unpark() {
        if (parked) {
            parked = false;
            locks.unpark();
        }
    }

    /**
     * The request's handler starts a thread, which may send statements of its own while this thread runs on or
     * waits for it: no statement of that thread takes anything of the engine for itself, so from here to its end
     * the request holds the engine alone, as a request that is not run beside others does throughout. Nothing
     * inside a query or a DML statement, which a thread started there does not outlive with a session.
     */
    public static void aloneFromHere() {
        final ScriptedRequest request = REQUESTS.get();
        if (request == null) {
            return;
        }
        request.unpark();
        if (request.leafDepth != 0) {
            return;
        }
        if (request.aloneDepth == 0) {
            request.settled();
            request.locks.alone();
        }
        // Never taken back: the request stays alone through every statement to come.
        request.aloneDepth++;
    }

    /**
     * The request running on this thread, for a thread it lends a statement to to ask what it holds.
     *
     * @return the request, or null where the thread runs none of this kind
     */
    public static ScriptedRequest bound() {
        return REQUESTS.get();
    }

    /**
     * Whether the request holds the engine alone now; any thread may ask.
     *
     * @return true while no other session's statement runs
     */
    public boolean holdsEngineAlone() {
        return locks.isAlone();
    }

    /** Whether a statement of that need may change the catalog. */
    private static boolean changesCatalog(final ScriptedStep step, final boolean keepsCatalog) {
        return step == ScriptedStep.ALONE && !keepsCatalog || step == ScriptedStep.PUBLISHES
            || step == ScriptedStep.PUBLISHES_BESIDE || step == ScriptedStep.PUBLISHES_HOLDING
            || step == ScriptedStep.ALONE_IN_DATABASE;
    }

    /**
     * A statement begins inside one that runs alone over rows only: where it may change the catalog, what was read
     * of the catalog is dropped now and again as the statement that runs alone ends.
     */
    private void reachedInsideAlone(final ScriptedStep step, final boolean keepsCatalog) {
        if (aloneDepth == 0 && locks.holdsDataAlone() && !locks.isAlone() && changesCatalog(step, keepsCatalog)) {
            // Inside a statement that holds the data and shares the engine. None is judged to reach a statement
            // that changes the catalog; one that does all the same takes the engine before the change.
            locks.alone();
            return;
        }
        if (overRows && changesCatalog(step, keepsCatalog)) {
            overRows = false;
            catalogTouched = true;
            CatalogReadings.still(false);
            locks.catalogChanged();
        }
    }

    private ScriptedStep entered(final ScriptedStep step, final boolean keepsCatalog, final String database,
                                 final RowsToHold rows) {
        if (leafDepth > 0) {
            // Inside a query or a DML statement: it runs under what that statement took.
            reachedInsideAlone(step, keepsCatalog);
            leafDepth++;
            return ScriptedStep.READS;
        }
        if (step != ScriptedStep.CARRIES) {
            leafDepth++;
        }
        if (aloneDepth > 0) {
            // Inside a statement that runs alone as a whole.
            reachedInsideAlone(step, keepsCatalog);
            if (step == ScriptedStep.ALONE) {
                if (!keepsCatalog && !locks.isAlone()) {
                    // Inside a statement that holds one database alone: what it reaches changes more than that
                    // database may, and takes the engine.
                    locks.alone();
                }
                aloneDepth++;
                return ScriptedStep.ALONE;
            }
            return step == ScriptedStep.CARRIES ? ScriptedStep.CARRIES : ScriptedStep.READS;
        }
        settled();
        // What an earlier statement held the data for is its transaction's by now.
        holdingData = false;
        if (step == ScriptedStep.ALONE) {
            if (keepsCatalog) {
                locks.aloneOverRows();
                overRows = true;
                CatalogReadings.still(true);
            } else {
                locks.alone();
            }
            aloneDepth++;
            return ScriptedStep.ALONE;
        }
        if (step == ScriptedStep.ALONE_IN_DATABASE) {
            locks.aloneInDatabase(database);
            aloneDepth++;
            if (locks.isAlone()) {
                // The request held the engine alone already, and goes on so.
                return ScriptedStep.ALONE;
            }
            // What it changes is committed after it ends, where its session commits each statement.
            holdingData = true;
            return ScriptedStep.ALONE_IN_DATABASE;
        }
        if (step == ScriptedStep.READS || step == ScriptedStep.PUBLISHES) {
            // It holds the data still while it runs.
            if (locks.isAlone()) {
                locks.read();
            } else {
                locks.yieldToWaiting();
                locks.read();
            }
        } else {
            // It takes what it needs of the data itself, or sends statements that do.
            locks.rest();
            locks.yieldToWaiting();
        }
        if (step == ScriptedStep.PUBLISHES || step == ScriptedStep.PUBLISHES_BESIDE) {
            publishPending = true;
        }
        if (step == ScriptedStep.PUBLISHES_BESIDE) {
            locks.compute();
            publishesBeside = true;
            StatementReadSet.begin();
        }
        if (step == ScriptedStep.READS_BESIDE) {
            locks.compute();
            readingBeside = true;
            OptimisticRead.begin(new OptimisticReadGate() {
                private boolean held;

                @Override
                public void holdData() {
                    locks.read();
                    held = true;
                }

                @Override
                public boolean holdsData() {
                    return held;
                }
            });
        }
        if (step == ScriptedStep.ENDS_TRANSACTION && rows != null) {
            locks.applyOver(rows, Collections.<RowsLocked>emptySet());
        } else if (step == ScriptedStep.HOLDS_DATA && database != null) {
            // A DML statement that changes rows of one database and names no other holds that database alone and
            // shares the data: it runs again holding all of it where it meets anything held (see
            // takeRefusal).
            locks.aloneInDatabaseSharingData(database);
        } else if (step == ScriptedStep.ENDS_TRANSACTION || step == ScriptedStep.HOLDS_DATA) {
            locks.apply();
        }
        if (step == ScriptedStep.PUBLISHES_HOLDING) {
            locks.apply();
            publishPending = true;
            publishesHolding = true;
        }
        holdingData = step == ScriptedStep.HOLDS_DATA || step == ScriptedStep.PUBLISHES_HOLDING;
        if (step == ScriptedStep.COMPUTES || step == ScriptedStep.COMPUTES_IN_TRANSACTION) {
            locks.compute();
            computing = true;
            OptimisticWrite.begin(new OptimisticWriteGate() {
                @Override
                public void holdDataShared() {
                    locks.holdDataShared();
                }

                @Override
                public void releaseDataShared() {
                    locks.releaseDataShared();
                }

                @Override
                public void takeExclusive() {
                    locks.apply();
                }

                @Override
                public void takeExclusiveOver(final RowsToHold rows, final Set<RowsLocked> read) {
                    locks.applyOver(rows, read);
                }

                @Override
                public boolean isExclusive() {
                    return locks.holdsDataAlone();
                }
            });
        }
        return step;
    }

    /**
     * A statement has ended. One that ran alone and leaves nothing to commit lets the engine go here; one whose
     * transaction is still open, or that failed, leaves the engine alone for the commit or the undoing that follows.
     *
     * @param entered what {@link #enter} answered for it
     * @param settled whether the statement ended without a failure and with no transaction open
     */
    public static void leave(final ScriptedStep entered, final boolean settled) {
        leave(entered, settled, false);
    }

    /**
     * {@link #leave(ScriptedStep, boolean)} for a statement of which it is known whether a transaction that
     * outlives it is open: what such a statement changed holding the data alone stays in that transaction, so the
     * data is let go as the statement ends rather than held to a commit that is not the statement's own.
     *
     * @param entered what {@link #enter} answered for it
     * @param settled whether the statement ended without a failure and with no transaction open
     * @param lasting whether a transaction that outlives the statement is open
     */
    public static void leave(final ScriptedStep entered, final boolean settled, final boolean lasting) {
        final ScriptedRequest request = REQUESTS.get();
        if (request == null || entered == null) {
            return;
        }
        request.left(entered);
        if (request.aloneDepth != 0 || request.leafDepth != 0) {
            return;
        }
        if (request.holdingData) {
            // What the statement changed holding the data is committed after it ends, where its session commits
            // each statement: the data is let go then (see transactionEnded), or here where nothing is left to
            // commit or the changes are a lasting transaction's.
            if (settled || lasting) {
                request.heldDataEnded();
            }
            return;
        }
        if (!request.locks.isAlone()) {
            request.rested();
        } else if (settled) {
            request.locks.rest();
        }
    }

    private void left(final ScriptedStep entered) {
        if (entered != ScriptedStep.CARRIES) {
            leafDepth--;
        }
        if (entered == ScriptedStep.ALONE) {
            aloneDepth--;
            if (aloneDepth == 0) {
                aloneOverRowsEnded();
            }
        }
        if (entered == ScriptedStep.ALONE_IN_DATABASE) {
            aloneDepth--;
        }
        if (entered == ScriptedStep.READS_BESIDE && readingBeside) {
            readingBeside = false;
            OptimisticRead.end();
            if (!locks.isAlone()) {
                locks.rest();
            }
        }
        if (entered == ScriptedStep.COMPUTES_IN_TRANSACTION) {
            // Its changes stay in the transaction: nothing of it is left to commit holding the data.
            settled();
        }
        if (entered == ScriptedStep.ENDS_TRANSACTION && !locks.isAlone()) {
            locks.rest();
        }
        if (entered == ScriptedStep.PUBLISHES_BESIDE && publishesBeside) {
            // The statement ended before it had rows to store: it reads on.
            publishesBeside = false;
            StatementReadSet.end();
            if (!locks.isAlone()) {
                locks.rest();
            }
        }
        if (entered == ScriptedStep.PUBLISHES_HOLDING) {
            publishPending = false;
            publishesHolding = false;
            if (published) {
                published = false;
                aloneDepth--;
                holdingData = false;
            }
        }
        if (entered == ScriptedStep.PUBLISHES || entered == ScriptedStep.PUBLISHES_BESIDE) {
            publishPending = false;
            if (published) {
                published = false;
                aloneDepth--;
            }
            if (publishedBeside) {
                publishedBeside = false;
                if (!locks.isAlone()) {
                    locks.rest();
                }
            }
        }
    }

    /**
     * Whether the statement running reads holding the data still and has yet to take what it changes the catalog
     * under (see {@link ScriptedStep#PUBLISHES}).
     *
     * @return true before such a statement's {@link #publish}
     */
    public static boolean publishes() {
        final ScriptedRequest request = REQUESTS.get();
        return request != null && request.publishPending && !request.publishesHolding && !request.publishesBeside;
    }

    /**
     * The statement running has computed the rows it stores: from here on it changes the engine, and runs alone, as
     * the rest of it does and its commit. Nothing outside such a statement, and nothing a second time.
     */
    public static void publish() {
        publish(false);
    }

    /**
     * {@link #publish()} for a statement that may change nothing but what its own session reaches: a temporary
     * table of the session's. It takes the data alone and goes on sharing the engine, so the other sessions'
     * statements that compute or read without the data are not held up, and it lets the data go as it ends.
     *
     * @param ownOnly whether what the statement changes from here on is reached by its own session alone
     */
    public static void publish(final boolean ownOnly) {
        publish(ownOnly, null);
    }

    /**
     * {@link #publish(boolean)} for a statement of which the database its table belongs to is known: a table that
     * is not its session's own is stored holding that database and the data alone, as a statement that changes one
     * database is run (see {@link ScriptedStep#ALONE_IN_DATABASE}), where it took the engine.
     *
     * @param ownOnly  whether what the statement changes from here on is reached by its own session alone
     * @param database the database the statement changes, or null for one that takes the engine
     */
    public static void publish(final boolean ownOnly, final String database) {
        publish(ownOnly, database, null);
    }

    /**
     * {@link #publish(boolean, String)} for a statement of which the database its table is in is known where the
     * table is its session's own: it is stored holding that database alone, the data shared (see
     * {@link ScriptedLocks#publishInDatabase}).
     *
     * @param ownOnly     whether what the statement changes from here on is reached by its own session alone
     * @param database    the database the statement changes, or null for one that takes the engine
     * @param ownDatabase the database the session's own table is in, or null
     */
    public static void publish(final boolean ownOnly, final String database, final String ownDatabase) {
        final ScriptedRequest request = REQUESTS.get();
        if (request == null || !request.publishPending) {
            return;
        }
        request.publishPending = false;
        if (request.publishesHolding) {
            // The query read holding the data alone, and the statement holds it still.
            if (ownOnly) {
                request.locks.publish();
                return;
            }
            // Its table is not its session's own: it takes its database, or the engine, which lets the data go on
            // the way, so what it read is dropped and it runs again, alone.
            request.takeToPublish(database);
            throw new StaleComputation();
        }
        // The query read without holding the data: its rows are whole where no table it read was written while it
        // read. They are looked at now, as the query ends - a table written later, while the statement waits for
        // the engine, leaves them the rows of the moment the query ended, which is what the table is created from.
        final boolean whole = !request.publishesBeside || StatementReadSet.unchanged();
        if (request.publishesBeside) {
            request.publishesBeside = false;
            StatementReadSet.end();
        }
        if (whole && ownOnly) {
            if (ownDatabase != null) {
                request.locks.publishInDatabase(ownDatabase);
            } else {
                request.locks.publish();
            }
            request.publishedBeside = true;
            return;
        }
        request.takeToPublish(database);
        if (!whole) {
            throw new StaleComputation();
        }
    }

    /** Takes what a statement stores a shared table under: its database and the data alone, or the engine. */
    private void takeToPublish(final String database) {
        if (database != null && !locks.isAlone()) {
            locks.aloneInDatabase(database);
            // What it stores is committed after it ends, where its session commits each statement.
            holdingData = true;
        } else {
            locks.alone();
        }
        published = true;
        aloneDepth++;
    }

    /**
     * The statement running, which holds one database alone, is about to change an object of another: it takes the
     * engine, letting its database and the data go on the way. Nothing where it holds the engine already, and
     * nothing outside such a request.
     */
    public static void needsEngine() {
        final ScriptedRequest request = REQUESTS.get();
        if (request != null && request.aloneDepth > 0 && !request.locks.isAlone()) {
            request.locks.alone();
            request.holdingData = false;
        }
    }

    /**
     * The statement running has changed what it changes of the catalog, holding the data alone: its table is in its
     * session's part of the catalog, empty, and the rows it stores there no other session reads. It lets the data go
     * and stores them sharing the engine. Nothing for a statement that took the engine alone.
     */
    public static void published() {
        final ScriptedRequest request = REQUESTS.get();
        if (request != null && request.publishedBeside) {
            request.locks.compute();
        }
    }

    /**
     * The statement running failed while its query read without holding the data. Rows that moved under the query
     * may have caused the failure, so the statement looks whether any did, and takes the engine alone.
     *
     * @return whether a table the query read was written meanwhile, in which case the statement runs again, alone
     */
    public static boolean failedOverMovedRows() {
        final ScriptedRequest request = REQUESTS.get();
        if (request == null || !request.publishesBeside) {
            return false;
        }
        request.publishesBeside = false;
        request.publishPending = false;
        final boolean moved = !StatementReadSet.unchanged();
        StatementReadSet.end();
        request.locks.alone();
        request.published = true;
        request.aloneDepth++;
        return moved;
    }

    /**
     * A transaction of the thread has ended: a DML statement that computed its changes has committed them, or they
     * were rolled back, and the request reads on.
     */
    static void transactionEnded() {
        final ScriptedRequest request = REQUESTS.get();
        if (request != null) {
            request.settled();
            if (request.aloneDepth == 0 && request.leafDepth == 0) {
                request.heldDataEnded();
            }
            if (request.aloneDepth == 0 && request.leafDepth == 0 && request.locks.isAlone()) {
                // A statement that ran alone has committed: the request rests.
                request.locks.rest();
            }
        }
    }

    /**
     * Whether the statement running met something another request held while it held its database sharing the
     * data: it holds all of the data alone since, and runs again once what it changed is dropped. Asking forgets it.
     *
     * @return true once for each such meeting
     */
    public static boolean takeRefusal() {
        final ScriptedRequest request = REQUESTS.get();
        return request != null && request.locks.takeRefusal();
    }

    /** Keeps a refusal {@link #takeRefusal} answered for the next to ask it. */
    public static void keepRefusal() {
        final ScriptedRequest request = REQUESTS.get();
        if (request != null) {
            request.locks.keepRefusal();
        }
    }

    /** The request fails as a whole: what undoes it runs alone. */
    public static void failed() {
        final ScriptedRequest request = REQUESTS.get();
        if (request != null) {
            request.unpark();
            request.aloneOverRowsEnded();
            request.publishedBeside = false;
            request.publishesHolding = false;
            request.holdingData = false;
            if (request.computing) {
                OptimisticWrite.end();
                request.computing = false;
            }
            if (request.readingBeside) {
                OptimisticRead.end();
                request.readingBeside = false;
            }
            if (request.publishesBeside) {
                StatementReadSet.end();
                request.publishesBeside = false;
            }
            request.locks.alone();
        }
    }

    /** What a statement changed holding the data alone is committed, dropped or left to its transaction. */
    private void heldDataEnded() {
        if (holdingData) {
            holdingData = false;
            if (!locks.isAlone()) {
                locks.rest();
            }
        }
    }

    /** The statement that ran alone has ended: where a statement it reached changed the catalog, that is whole. */
    private void aloneOverRowsEnded() {
        if (overRows) {
            overRows = false;
            CatalogReadings.still(false);
        }
        if (catalogTouched) {
            catalogTouched = false;
            locks.catalogChanged();
        }
    }

    /**
     * Lets go of the data a DML statement held to apply its changes, once they are committed or dropped: what is
     * left of the statement takes the data again where it reads rows.
     */
    private void settled() {
        if (!computing) {
            return;
        }
        computing = false;
        OptimisticWrite.end();
        if (!locks.isAlone()) {
            locks.rest();
        }
    }
}
