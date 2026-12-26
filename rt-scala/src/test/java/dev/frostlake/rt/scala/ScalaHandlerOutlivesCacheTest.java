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

package dev.frostlake.rt.scala;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.ResultSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A Scala handler goes on working once the cache of compiled bodies has let its body go for newer ones: the classes
 * its body defines beside the handler's - another object, a class it makes - are loaded when the handler first
 * reaches them, however many bodies were compiled meanwhile, and a function whose body the cache let go is compiled
 * again when it is next called.
 *
 * <p>The cache is bounded to two bodies for the test, so the class is embedded-only.
 */
public class ScalaHandlerOutlivesCacheTest extends BaseDatabaseTest {

    private int limit;

    @BeforeEach
    public void boundTheCache() {
        limit = ScalaCompiler.limitCacheTo(2);
    }

    @AfterEach
    public void unboundTheCache() {
        ScalaCompiler.limitCacheTo(limit);
    }

    @Test
    public void aHandlerLoadsItsBodysOtherClassesAfterTheCacheLetTheBodyGo() throws Exception {
        final Class<?> handler = ScalaCompiler.compileCached("""
            object Late { def twice(x: Int): Int = x * 2 }
            class Extra(val n: Int) { def more: Int = n }
            object H { def f(x: Int): Int = Late.twice(x) + new Extra(1).more }
            """, "H", "in function H with handler H.f");
        // Three more bodies are compiled: the first is the cache's no longer.
        for (int i = 0; i < 3; i++) {
            ScalaCompiler.compileCached("object F" + i + " { def f(): Int = " + i + " }", "F" + i,
                "in function F" + i + " with handler F" + i + ".f");
        }
        // The handler runs now for the first time, and reaches the other classes of its body.
        final Object module = handler.getField("MODULE$").get(null);
        assertEquals(Integer.valueOf(43), handler.getMethod("f", int.class).invoke(module, Integer.valueOf(21)));
    }

    @Test
    public void functionsAnswerInTurnThoughTheCacheHoldsFewerBodies() {
        for (int i = 0; i < 4; i++) {
            engine.execute("CREATE OR REPLACE FUNCTION turn_" + i + "(x INTEGER) RETURNS INTEGER LANGUAGE SCALA"
                + " RUNTIME_VERSION = '2.12' HANDLER = 'T.f' AS $$\n"
                + "object Add { def of(x: Int): Int = x + " + i + " }\n"
                + "object T { def f(x: Int): Int = Add.of(x) }\n$$");
        }
        for (int round = 0; round < 2; round++) {
            for (int i = 0; i < 4; i++) {
                assertEquals(String.valueOf(10 + i), scalar("SELECT turn_" + i + "(10)"));
            }
        }
    }

    private String scalar(final String sql) {
        final ResultSet rs = engine.executeQuery(sql);
        return rs.getRows().get(0).getValue(0).toString();
    }
}
