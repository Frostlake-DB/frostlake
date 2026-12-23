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

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A session's parameters read beside the session's own next request: what renders a request's answer reads the zone,
 * the JSON width and the column-case flag once the request is over, while another request of the same session may be
 * setting parameters. A parameter the session has set is read as set throughout, and a copy of them all is whole.
 */
public class SessionParametersReadBesideWritesTest {

    private static final int ROUNDS = 20;
    private static final int WRITES = 50_000;

    @Test
    public void aParameterTheSessionSetIsReadAsSetWhileItSetsOthers() throws InterruptedException {
        for (int round = 0; round < ROUNDS; round++) {
            final SessionSettings settings = new SessionSettings();
            final SessionContext context = new SessionContext();
            context.bindSettings(settings);
            try {
                context.setSessionParameter("TIMEZONE", "Europe/Warsaw");
            } finally {
                context.unbindSettings();
            }
            final CountDownLatch begin = new CountDownLatch(1);
            final CountDownLatch written = new CountDownLatch(1);
            final AtomicReference<String> wrong = new AtomicReference<String>();
            final Thread nextRequest = new Thread(new Runnable() {
                @Override
                public void run() {
                    context.bindSettings(settings);
                    try {
                        begin.await(10, TimeUnit.SECONDS);
                        for (int i = 0; i < WRITES; i++) {
                            context.setSessionParameter("P" + i, Integer.valueOf(i));
                        }
                    } catch (final InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    } finally {
                        context.unbindSettings();
                        written.countDown();
                    }
                }
            });
            final Thread answer = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        begin.await(10, TimeUnit.SECONDS);
                        long reads = 0;
                        while (written.getCount() != 0 && wrong.get() == null) {
                            final Object zone = settings.getParameter("timezone");
                            if (!"Europe/Warsaw".equals(zone)) {
                                wrong.set("TIMEZONE read as " + zone);
                            }
                            if ((++reads & 1023) == 0) {
                                final Map<String, Object> all = settings.setParameters();
                                if (!"Europe/Warsaw".equals(all.get("TIMEZONE"))
                                        || !Integer.valueOf(1).equals(all.get("MULTI_STATEMENT_COUNT"))) {
                                    wrong.set("a copy of the parameters without TIMEZONE or MULTI_STATEMENT_COUNT");
                                }
                            }
                        }
                    } catch (final InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    } catch (final RuntimeException failed) {
                        wrong.set("reading failed: " + failed);
                    }
                }
            });
            nextRequest.start();
            answer.start();
            begin.countDown();
            nextRequest.join(60_000);
            answer.join(60_000);
            assertFalse(nextRequest.isAlive(), "the session's next request never ended");
            assertFalse(answer.isAlive(), "the reader never ended");
            assertNull(wrong.get(), "round " + round);
            assertEquals(WRITES + 2, settings.setParameters().size());
        }
    }

    @Test
    public void aResetLeavesANewSessionsParameters() {
        final SessionSettings settings = new SessionSettings();
        final SessionContext context = new SessionContext();
        context.bindSettings(settings);
        try {
            context.setSessionParameter("QUERY_TAG", "t");
            context.setSessionParameter("WEEK_START", null);
            assertTrue(context.getAllSessionParameters().containsKey("WEEK_START"));
            assertNull(context.getSessionParameter("WEEK_START"));
            assertEquals("t", settings.getParameter("query_tag"));
            context.unsetSessionParameter("QUERY_TAG");
            assertNull(settings.getParameter("QUERY_TAG"));
        } finally {
            context.unbindSettings();
        }
        settings.reset();
        assertEquals(1, settings.setParameters().size());
        assertEquals(Integer.valueOf(1), settings.getParameter("MULTI_STATEMENT_COUNT"));
    }
}
