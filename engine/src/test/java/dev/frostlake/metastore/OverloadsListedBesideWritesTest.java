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

import dev.frostlake.metastore.model.Function;
import dev.frostlake.metastore.model.Parameter;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.types.NumericType;
import dev.frostlake.types.StringType;

import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A schema's routines listed beside a statement that creates and drops an overload: a statement that changes one
 * database's routines holds that database alone, and a walk over every schema's routines - the one that judges what
 * a request reaches - shares no database, so it lists a name's overloads while one is added or removed. Every listing
 * is whole: the overloads that stand throughout, and never a gap where one was removed.
 */
public class OverloadsListedBesideWritesTest {

    private static final int CYCLES = 300_000;

    @Test
    public void aListingBesideACreateAndADropHoldsEveryStandingOverloadAndNoGap() throws InterruptedException {
        final Schema schema = new Schema("S");
        final Function standing = new Function("F", Collections.<Parameter>emptyList(), NumericType.NUMBER, "1",
            false);
        schema.addFunction(standing);
        final CountDownLatch begin = new CountDownLatch(1);
        final CountDownLatch written = new CountDownLatch(1);
        final AtomicReference<String> wrong = new AtomicReference<String>();
        final Thread statement = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    begin.await(10, TimeUnit.SECONDS);
                    for (int cycle = 0; cycle < CYCLES && wrong.get() == null; cycle++) {
                        final Function number = new Function("F",
                            Collections.singletonList(new Parameter("X", NumericType.NUMBER)), NumericType.NUMBER,
                            "X", false);
                        final Function text = new Function("F",
                            Collections.singletonList(new Parameter("X", StringType.VARCHAR)), NumericType.NUMBER,
                            "1", false);
                        schema.addFunction(number);
                        schema.addFunction(text);
                        schema.removeFunction(number);
                        schema.removeFunction(text);
                    }
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } catch (final RuntimeException failed) {
                    wrong.compareAndSet(null, "the statement failed: " + failed);
                } finally {
                    written.countDown();
                }
            }
        });
        final Thread listing = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    begin.await(10, TimeUnit.SECONDS);
                    while (written.getCount() != 0 && wrong.get() == null) {
                        judge(schema.allFunctions(), "every function");
                        judge(schema.getFunctions(), "the functions the session reaches");
                        judge(schema.getFunctionOverloads("F"), "the overloads of the name");
                    }
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } catch (final RuntimeException failed) {
                    wrong.compareAndSet(null, "the listing failed: " + failed);
                }
            }

            private void judge(final List<Function> listed, final String what) {
                boolean stands = false;
                for (final Function function : listed) {
                    if (function == null) {
                        wrong.compareAndSet(null, what + ": a gap among " + listed.size());
                        return;
                    }
                    stands = stands || function == standing;
                }
                if (!stands || listed.size() > 3) {
                    wrong.compareAndSet(null, what + ": " + listed.size() + " listed, the standing one "
                        + (stands ? "among them" : "missing"));
                }
            }
        });
        statement.start();
        listing.start();
        begin.countDown();
        statement.join(120_000);
        listing.join(120_000);
        assertFalse(statement.isAlive(), "the statement never ended");
        assertFalse(listing.isAlive(), "the listing never ended");
        assertNull(wrong.get());
        assertEquals(Collections.singletonList(standing), schema.allFunctions());
    }
}
