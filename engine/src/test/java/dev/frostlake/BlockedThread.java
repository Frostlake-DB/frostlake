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

package dev.frostlake;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * Waits, in a test that sets an interleaving up itself, until a thread stands still inside a method: blocked on a
 * monitor, or waiting for a lock or a condition. The wait ends: a thread that ends instead, or never comes to stand
 * there, fails the test with where it stands.
 */
public final class BlockedThread {

    /** Far beyond any wait of a run that works, on a loaded machine too. */
    private static final long LIMIT_SECONDS = 300;

    private BlockedThread() {
    }

    /**
     * Waits until a thread stands still with a method of a class on its stack and, where one is named, another
     * method of that class not on it.
     *
     * @param thread  the thread, started
     * @param owner   the class of the methods
     * @param inside  the method the thread stands in
     * @param outside a method the thread has not entered, or null
     */
    public static void await(final Thread thread, final Class<?> owner, final String inside, final String outside) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LIMIT_SECONDS);
        while (System.nanoTime() < deadline) {
            if (!thread.isAlive()) {
                fail("The thread \"" + thread.getName() + "\" ended instead of waiting in " + inside);
            }
            if (standsStill(thread) && standsIn(thread, owner, inside, outside)) {
                return;
            }
            Thread.onSpinWait();
        }
        final StringBuilder where = new StringBuilder();
        for (final StackTraceElement frame : thread.getStackTrace()) {
            where.append("\n    at ").append(frame);
        }
        fail("The thread \"" + thread.getName() + "\" has not come to wait in " + inside + ". It stands" + where);
    }

    /**
     * Whether a thread stands still with a method of a class on its stack.
     *
     * @param thread the thread
     * @param owner  the class of the method
     * @param inside the method
     * @return true when it is blocked or waits there now
     */
    public static boolean standsStillIn(final Thread thread, final Class<?> owner, final String inside) {
        return standsStill(thread) && standsIn(thread, owner, inside, null);
    }

    private static boolean standsStill(final Thread thread) {
        final Thread.State state = thread.getState();
        return state == Thread.State.BLOCKED || state == Thread.State.WAITING
            || state == Thread.State.TIMED_WAITING;
    }

    private static boolean standsIn(final Thread thread, final Class<?> owner, final String inside,
                                    final String outside) {
        boolean in = false;
        boolean out = false;
        for (final StackTraceElement frame : thread.getStackTrace()) {
            if (owner.getName().equals(frame.getClassName())) {
                in |= inside.equals(frame.getMethodName());
                out |= outside != null && outside.equals(frame.getMethodName());
            }
        }
        return in && !out;
    }
}
