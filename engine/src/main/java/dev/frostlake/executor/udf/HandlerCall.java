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

package dev.frostlake.executor.udf;

/**
 * One run of a stored procedure's handler, as the session handed to that handler sees it: begun on the thread that
 * runs the CALL before the session is made, ended on it when the handler has returned or raised.
 *
 * <p>A statement the session takes from another thread runs under what the CALL's statement holds of the engine
 * and takes nothing itself, which is sound only while the handler is still running: the CALL's thread then does
 * nothing in the engine but wait for its handler. So a run that has ended refuses such a statement, and the end of
 * a run waits for one that is under way, as a handler that joined its thread would have.
 */
public final class HandlerCall {

    /** The refusal of a statement sent through a session whose procedure's handler has returned. */
    public static final String ENDED = "The session of a stored procedure cannot be used once the procedure's"
        + " handler has returned: a query was submitted from a thread that outlived it";

    /** The run the calling thread's handler belongs to; a handler that CALLs another begins a run inside its own. */
    private static final ThreadLocal<HandlerCall> CURRENT = new ThreadLocal<HandlerCall>();

    /** The run this one began inside, current again once this one has ended. */
    private final HandlerCall outer;

    /** How many statements other threads sent are under way; guarded by this run's monitor. */
    private int lentUnderWay;

    /** Whether the handler has returned; guarded by this run's monitor. */
    private boolean ended;

    private HandlerCall(final HandlerCall outer) {
        this.outer = outer;
    }

    /**
     * Begins a handler's run on the calling thread, which must {@link #end} it.
     *
     * @return the run
     */
    public static HandlerCall begin() {
        final HandlerCall call = new HandlerCall(CURRENT.get());
        CURRENT.set(call);
        return call;
    }

    /**
     * The run the calling thread is in, for a session made now to belong to.
     *
     * @return the run, or null on a thread that runs no handler
     */
    public static HandlerCall current() {
        return CURRENT.get();
    }

    /**
     * Ends the run on the thread that began it: a statement another thread sent through the session is waited for,
     * and none is taken from another thread afterwards. The wait holds nothing but what the CALL's statement held
     * while its handler ran, and ends when that statement does. Ending a run again changes nothing.
     */
    public void end() {
        boolean interrupted = false;
        synchronized (this) {
            if (ended) {
                return;
            }
            while (lentUnderWay > 0) {
                try {
                    wait();
                } catch (final InterruptedException interruption) {
                    // The statement under way still runs under this thread's hold: it is waited for all the same.
                    interrupted = true;
                }
            }
            ended = true;
        }
        if (outer == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(outer);
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Admits a statement a thread other than the CALL's sends through the handler's session, which must
     * {@link #leaveLent} once the statement has run.
     *
     * @throws UnsupportedOperationException when the handler has returned
     */
    public synchronized void enterLent() {
        if (ended) {
            throw new UnsupportedOperationException(ENDED);
        }
        lentUnderWay++;
    }

    /** Ends what {@link #enterLent} admitted. */
    public synchronized void leaveLent() {
        lentUnderWay--;
        notifyAll();
    }
}
