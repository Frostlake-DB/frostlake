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

package dev.frostlake.values;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A tree read to be kept holds its objects' keys once for all objects of the same keys and a short string read a
 * moment ago once, and reads, compares, copies and prints as the tree any other reader makes.
 */
public class CompactNodesTest {

    private static final JsonMapper COMPACT = JsonMapper.builder().nodeFactory(CompactNodes.factory())
        .enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private static final JsonMapper PLAIN = JsonMapper.builder()
        .enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

    private static final String DOCUMENT = """
        {"action":"UPDATE","reading":{"id":"f-%d","state":"ACTIVE","origin":{"vendor":"acme","probe":null},
        "scores":[1,2.50,{"kind":"cvss","value":7.1}],"seen":true,"count":%d}}""";

    private static String document(final int row) {
        return String.format(DOCUMENT, row, row);
    }

    @Test
    public void objectsOfTheSameKeysShareTheirKeysAtEveryDepth() {
        final JsonNode first = COMPACT.readTree(document(1));
        final JsonNode second = COMPACT.readTree(document(2));
        assertTrue(CompactNodes.isShaped(first));
        assertTrue(CompactNodes.shareKeys(first, second));
        assertTrue(CompactNodes.shareKeys(first.get("reading"), second.get("reading")));
        assertTrue(CompactNodes.shareKeys(first.get("reading").get("origin"), second.get("reading").get("origin")));
        assertTrue(CompactNodes.shareKeys(first.get("reading").get("scores").get(2),
            second.get("reading").get("scores").get(2)));
        assertFalse(CompactNodes.shareKeys(first, first.get("reading")));
    }

    @Test
    public void aTreeOfAnotherReaderSharesNothing() {
        final JsonNode plain = PLAIN.readTree(document(1));
        assertFalse(CompactNodes.isShaped(plain));
        assertFalse(CompactNodes.shareKeys(plain, COMPACT.readTree(document(1))));
        assertFalse(CompactNodes.shareKeys(plain, plain));
    }

    @Test
    public void aShortStringReadAgainIsTheNodeReadBefore() {
        final JsonNode first = COMPACT.readTree(document(1));
        final JsonNode second = COMPACT.readTree(document(2));
        assertSame(first.get("action"), second.get("action"));
        assertSame(first.get("reading").get("state"), second.get("reading").get("state"));
        assertSame(first.get("reading").get("origin").get("vendor"),
            second.get("reading").get("origin").get("vendor"));
        assertNotSame(first.get("reading").get("id"), second.get("reading").get("id"));
        assertEquals("f-1", first.get("reading").get("id").asString());
        assertEquals("f-2", second.get("reading").get("id").asString());
    }

    @Test
    public void aLongStringIsItsOwnNode() {
        final String text = "x".repeat(200);
        final JsonNode first = COMPACT.readTree("{\"long\":\"" + text + "\"}");
        final JsonNode second = COMPACT.readTree("{\"long\":\"" + text + "\"}");
        assertNotSame(first.get("long"), second.get("long"));
        assertEquals(first, second);
    }

    @Test
    public void itEqualsAndPrintsAsTheTreeOfAnyOtherReader() {
        final JsonNode compact = COMPACT.readTree(document(7));
        final JsonNode plain = PLAIN.readTree(document(7));
        assertEquals(plain, compact);
        assertEquals(compact, plain);
        assertEquals(plain.hashCode(), compact.hashCode());
        assertEquals(plain.toString(), compact.toString());
        assertEquals(VariantText.canonical(plain), VariantText.canonical(compact));
        assertEquals(VariantOrder.comparisonKey(plain), VariantOrder.comparisonKey(compact));
        assertEquals(0, VariantOrder.compare(plain, compact));
        assertEquals(new ArrayList<>(plain.get("reading").propertyNames()),
            new ArrayList<>(compact.get("reading").propertyNames()));
        assertEquals("[id, state, origin, scores, seen, count]",
            new ArrayList<>(compact.get("reading").propertyNames()).toString());
        assertEquals(new ArrayList<>(plain.get("reading").values()), new ArrayList<>(compact.get("reading").values()));
        assertEquals(plain.at("/reading/scores/2/value"), compact.at("/reading/scores/2/value"));
        assertFalse(compact.equals(PLAIN.readTree(document(8))));
    }

    @Test
    public void aCopyAndAMemberObjectAreMadeTheSameWayAndTheOriginalIsLeftAsItWas() {
        final ObjectNode original = (ObjectNode) COMPACT.readTree(document(3));
        final ObjectNode copy = original.deepCopy();
        assertTrue(CompactNodes.shareKeys(original, copy));
        assertTrue(CompactNodes.shareKeys(original.get("reading"), copy.get("reading")));
        assertNotSame(original.get("reading"), copy.get("reading"));
        copy.put("extra", 1);
        ((ObjectNode) copy.get("reading")).remove("state");
        copy.putObject("made").put("inside", true);
        assertTrue(CompactNodes.isShaped(copy.get("made")));
        assertEquals(PLAIN.readTree(document(3)), original);
        assertEquals("[action, reading, extra, made]", new ArrayList<>(copy.propertyNames()).toString());
        assertEquals("[id, origin, scores, seen, count]",
            new ArrayList<>(copy.get("reading").propertyNames()).toString());
        copy.retain(Arrays.asList("extra", "made"));
        assertEquals("{\"extra\":1,\"made\":{\"inside\":true}}", copy.toString());
        copy.removeAll();
        assertEquals("{}", copy.toString());
    }

    @Test
    public void aKeyNamedTwiceKeepsItsLastValueInItsFirstPlace() {
        final JsonNode compact = COMPACT.readTree("{\"a\":1,\"b\":2,\"a\":3}");
        assertEquals("{\"a\":3,\"b\":2}", compact.toString());
        assertEquals(PLAIN.readTree("{\"a\":1,\"b\":2,\"a\":3}"), compact);
    }
}
