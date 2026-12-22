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

import org.junit.jupiter.api.Test;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** An {@link EngineThreadLocal} reads and writes as a plain thread-local does. */
public class EngineThreadLocalTest {

    @Test
    public void eachThreadReadsItsOwnValue() throws Exception {
        final EngineThreadLocal<String> local = new EngineThreadLocal<String>();
        local.set("here");
        final ExecutorService other = Executors.newSingleThreadExecutor();
        try {
            assertEquals("null, there", other.submit(new Callable<String>() {
                @Override
                public String call() {
                    final String before = local.get();
                    local.set("there");
                    return before + ", " + local.get();
                }
            }).get());
        } finally {
            other.shutdownNow();
        }
        assertEquals("here", local.get());
    }

    @Test
    public void aRemovedValueIsInitialAgain() {
        final int[] made = new int[1];
        final EngineThreadLocal<Integer> local = new EngineThreadLocal<Integer>() {
            @Override
            protected Integer initialValue() {
                made[0]++;
                return Integer.valueOf(made[0]);
            }
        };
        assertEquals(1, local.get());
        assertEquals(1, local.get());
        local.set(Integer.valueOf(7));
        assertEquals(7, local.get());
        local.remove();
        assertEquals(2, local.get());
        local.set(null);
        assertNull(local.get());
        assertEquals(2, made[0]);
    }

    @Test
    public void aValueLastsWhileItsThreadAndItsHolderLive() {
        final EngineThreadLocal<Object> local = new EngineThreadLocal<Object>();
        local.set(new StringBuilder("kept"));
        System.gc();
        assertEquals("kept", String.valueOf(local.get()));
    }
}
