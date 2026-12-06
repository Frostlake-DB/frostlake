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

/**
 * A request that runs a block or a procedure beside other sessions' requests. It shares the engine as a query does,
 * and each statement it runs takes what that statement needs, when it begins: a query reads on, without holding
 * the data where it reaches nothing but tables' rows (see {@link OptimisticRead}); a DML statement
 * that reaches nothing but tables' rows computes its changes beside other sessions' statements and takes the data
 * alone to apply them (see {@link OptimisticWrite}); a CREATE TABLE … AS SELECT reads until it has its rows and
 * takes the engine alone to store them; anything else takes the engine alone. A statement that ran alone lets
 * the engine go as it ends, or as its transaction commits where it left one open, so its commit runs alone too. Between two statements the
 * request lets a waiting request take the engine alone, so nothing waits for a whole procedure.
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

    /** Whether a DML statement computes, or has computed and not yet committed. */
    private boolean computing;

    /** Whether the statement running is a query that reads without holding the data. */
    private boolean readingBeside;

    /** Whether the statement running has rows to compute before it takes the engine alone to store them. */
    private boolean publishPending;

    /** Whether the statement running took the engine alone to store the rows it computed. */
    private boolean published;

    private ScriptedRequest(final ScriptedLocks locks) {
        this.locks = locks;
    }

    /**
     * The request running on this thread runs its statements beside other sessions' requests.
     *
     * @param locks its holds on the engine; it reads to begin with
     */
    public static void begin(final ScriptedLocks locks) {
        REQUESTS.set(new ScriptedRequest(locks));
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
     * A statement begins: the request takes what it needs.
     *
     * @param step what the statement needs
     * @return what to hand to {@link #leave} when the statement ends, or null outside such a request
     */
    public static ScriptedStep enter(final ScriptedStep step) {
        final ScriptedRequest request = REQUESTS.get();
        if (request == null) {
            return null;
        }
        return request.entered(step);
    }

    private ScriptedStep entered(final ScriptedStep step) {
        if (leafDepth > 0) {
            // Inside a query or a DML statement: it runs under what that statement took.
            leafDepth++;
            return ScriptedStep.READS;
        }
        if (step != ScriptedStep.CARRIES) {
            leafDepth++;
        }
        if (aloneDepth > 0) {
            // Inside a statement that runs alone as a whole.
            if (step == ScriptedStep.ALONE) {
                aloneDepth++;
                return ScriptedStep.ALONE;
            }
            return step == ScriptedStep.CARRIES ? ScriptedStep.CARRIES : ScriptedStep.READS;
        }
        settled();
        if (step == ScriptedStep.ALONE) {
            locks.alone();
            aloneDepth++;
            return ScriptedStep.ALONE;
        }
        if (locks.isAlone()) {
            locks.read();
        } else {
            locks.yieldToWaiting();
        }
        if (step == ScriptedStep.PUBLISHES) {
            publishPending = true;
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
        if (step == ScriptedStep.COMPUTES) {
            locks.compute();
            computing = true;
            OptimisticWrite.begin(new OptimisticWriteGate() {
                @Override
                public void holdDataShared() {
                    // A statement of an open transaction runs alone in such a request, and never asks.
                }

                @Override
                public void releaseDataShared() {
                    // Nothing was taken.
                }

                @Override
                public void takeExclusive() {
                    locks.apply();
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
        final ScriptedRequest request = REQUESTS.get();
        if (request == null || entered == null) {
            return;
        }
        request.left(entered);
        if (settled && request.aloneDepth == 0 && request.leafDepth == 0 && request.locks.isAlone()) {
            request.locks.read();
        }
    }

    private void left(final ScriptedStep entered) {
        if (entered != ScriptedStep.CARRIES) {
            leafDepth--;
        }
        if (entered == ScriptedStep.ALONE) {
            aloneDepth--;
        }
        if (entered == ScriptedStep.READS_BESIDE && readingBeside) {
            readingBeside = false;
            OptimisticRead.end();
            if (!locks.isAlone()) {
                locks.read();
            }
        }
        if (entered == ScriptedStep.PUBLISHES) {
            publishPending = false;
            if (published) {
                published = false;
                aloneDepth--;
            }
        }
    }

    /**
     * The statement running has computed the rows it stores: from here on it changes the engine, and runs alone, as
     * the rest of it does and its commit. Nothing outside such a statement, and nothing a second time.
     */
    public static void publish() {
        final ScriptedRequest request = REQUESTS.get();
        if (request == null || !request.publishPending) {
            return;
        }
        request.publishPending = false;
        request.locks.alone();
        request.published = true;
        request.aloneDepth++;
    }

    /**
     * A transaction of the thread has ended: a DML statement that computed its changes has committed them, or they
     * were rolled back, and the request reads on.
     */
    static void transactionEnded() {
        final ScriptedRequest request = REQUESTS.get();
        if (request != null) {
            request.settled();
            if (request.aloneDepth == 0 && request.leafDepth == 0 && request.locks.isAlone()) {
                // A statement that ran alone has committed: the request reads on.
                request.locks.read();
            }
        }
    }

    /** The request fails as a whole: what undoes it runs alone. */
    public static void failed() {
        final ScriptedRequest request = REQUESTS.get();
        if (request != null) {
            if (request.computing) {
                OptimisticWrite.end();
                request.computing = false;
            }
            if (request.readingBeside) {
                OptimisticRead.end();
                request.readingBeside = false;
            }
            request.locks.alone();
        }
    }

    /** Lets go of the data a DML statement held to apply its changes, once they are committed or dropped. */
    private void settled() {
        if (!computing) {
            return;
        }
        computing = false;
        OptimisticWrite.end();
        if (!locks.isAlone()) {
            locks.read();
        }
    }
}
