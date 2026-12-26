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

import dev.frostlake.DatabaseEngine;
import dev.frostlake.EngineAccess;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A request whose judging fails - an Error as a deeply nested text is walked - lets the engine go, which it took to be
 * judged under: the requests after it that need the engine alone would wait for good otherwise.
 */
public class UnjudgedRequestLocksTest {

    private void letsTheEngineGo(final String sql) throws InterruptedException {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, "true");
        final DatabaseEngine engine = new DatabaseEngine(new EngineConfig(properties));
        try {
            final EngineAccess access = engine.access();
            final SessionContext session = new SessionContext() {
                @Override
                public String getCurrentDatabase() {
                    throw new StackOverflowError();
                }
            };
            assertThrows(StackOverflowError.class, new Executable() {
            @Override
            public void execute() {
                access.run(sql, session, null);
            }
        });
            final Thread next = new Thread(new Runnable() {
                @Override
                public void run() {
                    access.lockAlone();
                    access.unlockAlone();
                }
            });
            next.setDaemon(true);
            next.start();
            next.join(TimeUnit.SECONDS.toMillis(30));
            assertFalse(next.isAlive(), "the engine is free");
        } finally {
            engine.shutdown();
        }
    }

    @Test
    public void ofAQuery() throws InterruptedException {
        letsTheEngineGo("SELECT * FROM d.public.t");
    }

    @Test
    public void ofADmlStatement() throws InterruptedException {
        letsTheEngineGo("INSERT INTO d.public.t VALUES (1)");
    }
}
