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

package dev.frostlake.task;

import dev.frostlake.config.EngineConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Properties;
import java.util.concurrent.ThreadFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The threads a scheduler's timers keep follow the count of runs that wait for a lock, up to the pool's bound and
 * never below the four the timers start with; the bound is read from {@code tasks.maxThreads}.
 */
public class TimerPoolTest {

    private TimerPool pool;

    private TimerPool pool(final int mostThreads) {
        pool = new TimerPool(mostThreads, new ThreadFactory() {
            @Override
            public Thread newThread(final Runnable work) {
                final Thread thread = new Thread(work, "timer-pool-test");
                thread.setDaemon(true);
                return thread;
            }
        });
        return pool;
    }

    @AfterEach
    public void tearDown() {
        if (pool != null) {
            pool.shutdownNow();
        }
    }

    @Test
    public void aThreadMoreForEachWaitingRunUpToTheBoundAndBackAsTheyGoOn() {
        final TimerPool timers = pool(6);
        assertEquals(4, timers.getCorePoolSize());
        timers.runWaits();
        assertEquals(5, timers.getCorePoolSize());
        timers.runWaits();
        assertEquals(6, timers.getCorePoolSize());
        timers.runWaits();
        timers.runWaits();
        assertEquals(6, timers.getCorePoolSize(), "no thread more past the bound");
        assertEquals(4, timers.waitingRuns());
        timers.runGoesOn();
        assertEquals(6, timers.getCorePoolSize(), "three runs still wait: the bound's threads are still kept");
        timers.runGoesOn();
        assertEquals(6, timers.getCorePoolSize());
        timers.runGoesOn();
        assertEquals(5, timers.getCorePoolSize());
        timers.runGoesOn();
        assertEquals(4, timers.getCorePoolSize());
        assertEquals(0, timers.waitingRuns());
    }

    @Test
    public void aChangedBoundHoldsAtOnceForTheRunsThatWait() {
        final TimerPool timers = pool(64);
        timers.runWaits();
        timers.runWaits();
        timers.runWaits();
        assertEquals(7, timers.getCorePoolSize());
        timers.boundThreads(5);
        assertEquals(5, timers.getCorePoolSize());
        timers.boundThreads(1);
        assertEquals(4, timers.getCorePoolSize(), "never fewer than the timers' own threads");
        timers.boundThreads(100);
        assertEquals(7, timers.getCorePoolSize());
        timers.runGoesOn();
        timers.runGoesOn();
        timers.runGoesOn();
        assertEquals(4, timers.getCorePoolSize());
    }

    @Test
    public void aBoundBelowTheTimersOwnThreadsIsTheirOwnThreads() {
        final TimerPool timers = pool(0);
        timers.runWaits();
        timers.runWaits();
        assertEquals(4, timers.getCorePoolSize());
        timers.runGoesOn();
        timers.runGoesOn();
        assertEquals(4, timers.getCorePoolSize());
    }

    @Test
    public void theBoundIsReadFromTheConfiguration() {
        assertEquals(64, new EngineConfig(new Properties()).getTaskSchedulerMaxThreads());
        assertEquals(12, config("12").getTaskSchedulerMaxThreads());
        assertEquals(4, config("2").getTaskSchedulerMaxThreads(), "at least the timers' own threads");
        assertEquals(4, config("-5").getTaskSchedulerMaxThreads());
        assertEquals(64, config("many").getTaskSchedulerMaxThreads(), "the default for what is no number");
    }

    private static EngineConfig config(final String mostThreads) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_TASKS_MAX_THREADS, mostThreads);
        return new EngineConfig(properties);
    }
}
