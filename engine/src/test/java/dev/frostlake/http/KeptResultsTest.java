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
package dev.frostlake.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import dev.frostlake.config.EngineConfig;

import java.util.Arrays;
import java.util.Collections;
import java.util.Properties;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * The Snowflake endpoint keeps results by request: a text of several keeps its every statement's result and its own
 * together, named to the user who ran it, and the oldest requests are dropped once more than
 * {@code http.snowflake.keptRequests} came after them (256 unless set, at least 1).
 */
public class KeptResultsTest {

    private static ObjectNode result(final String text) {
        return JsonNodeFactory.instance.objectNode().put("text", text);
    }

    @Test
    public void aRequestsResultsAreKeptAndDroppedTogether() {
        final KeptResults kept = new KeptResults(2);
        kept.keep(Arrays.asList("a1", "a2", "a3"), Arrays.asList(result("1"), result("2"), result("3")), "U1");
        kept.keep(Collections.singletonList("b"), Collections.singletonList(result("b")), "U2");
        assertEquals("1", kept.get("a1").path("text").asString());
        assertEquals("U1", kept.ownerOf("a3"));
        kept.keep(Collections.singletonList("c"), Collections.singletonList(result("c")), "U1");
        assertNull(kept.get("a1"));
        assertNull(kept.get("a3"));
        assertNull(kept.ownerOf("a2"));
        assertEquals("U2", kept.ownerOf("b"));
        assertEquals("c", kept.get("c").path("text").asString());
    }

    @Test
    public void theBoundIsTheServersToSet() {
        assertEquals(256, new EngineConfig().getSnowflakeKeptRequests());
        final Properties set = new Properties();
        set.setProperty(EngineConfig.PROP_HTTP_SNOWFLAKE_KEPT_REQUESTS, "4000");
        assertEquals(4000, new EngineConfig(set).getSnowflakeKeptRequests());
        set.setProperty(EngineConfig.PROP_HTTP_SNOWFLAKE_KEPT_REQUESTS, "0");
        assertEquals(1, new EngineConfig(set).getSnowflakeKeptRequests());
    }
}
