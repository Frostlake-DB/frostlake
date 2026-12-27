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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.DoubleNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The objects and arrays documents hold alike are held once: two documents read from equal text share each such
 * part, a shared part refuses every change and a copy of it takes one, a part that is not member for member the
 * same stays with its document, the table that finds the parts never holds more than its bounds, and a document
 * that shares reads, compares and prints as the one any other reader makes.
 */
public class SharedObjectsTest {

    private static final JsonMapper COMPACT = JsonMapper.builder().nodeFactory(CompactNodes.factory())
        .enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private static final JsonMapper PLAIN = JsonMapper.builder()
        .enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

    private static final String DOCUMENT = """
        {"action":"UPDATE","reading":{"id":"f-%d","state":"ACTIVE","origin":{"vendor":"acme","probe":null,
        "ports":[22,443,{"kind":"tcp","open":true}]},"models":{"a":null,"b":{"score":null,"severity":"HIGH"}},
        "ratio":2.50,"count":%d}}""";

    /** The tests before this one in the JVM may have had a key followed by as many others as are learned. */
    @BeforeEach
    public void learnTheShapesAfresh() {
        LearnedShapes.forget();
    }

    private static JsonNode read(final String text) {
        return COMPACT.readTree(text);
    }

    private static JsonNode document(final SharedObjects table, final int row) {
        return table.share(read(String.format(DOCUMENT, row, row)));
    }

    private static SharedObjects table() {
        return new SharedObjects(1 << 10, 1 << 20);
    }

    @Test
    public void twoDocumentsReadFromEqualTextShareEachPartTheyHoldAlike() {
        final SharedObjects table = table();
        final JsonNode first = document(table, 1);
        final JsonNode second = document(table, 2);
        assertNotSame(first, second);
        assertNotSame(first.get("reading"), second.get("reading"));
        assertSame(first.get("reading").get("origin"), second.get("reading").get("origin"));
        assertSame(first.get("reading").get("origin").get("ports"), second.get("reading").get("origin").get("ports"));
        assertSame(first.get("reading").get("models"), second.get("reading").get("models"));
        assertSame(first.get("reading").get("models").get("b"), second.get("reading").get("models").get("b"));
        assertTrue(SharedObjects.isShared(first.get("reading").get("origin")));
        assertTrue(SharedObjects.isShared(first.get("reading").get("origin").get("ports")));
        assertTrue(SharedObjects.isShared(first.get("reading").get("origin").get("ports").get(2)));
        // The same text again is the same document, top to bottom.
        assertSame(first, document(table, 1));
        assertSame(second.get("reading"), document(table, 2).get("reading"));
        // Seven parts of the first document, and the top and the reading of the second.
        assertEquals(9, table.entries());
        assertTrue(table.found() >= 6, String.valueOf(table.found()));
    }

    @Test
    public void aDocumentThatSharesReadsComparesAndPrintsAsAnyOther() {
        final SharedObjects table = table();
        for (int row = 0; row < 50; row++) {
            final String text = String.format(DOCUMENT, row % 7, row % 3);
            final JsonNode shared = table.share(read(text));
            final JsonNode plain = PLAIN.readTree(text);
            assertEquals(plain, shared);
            assertEquals(shared, plain);
            assertEquals(plain.hashCode(), shared.hashCode());
            assertEquals(plain.toString(), shared.toString());
            assertEquals(plain.toPrettyString(), shared.toPrettyString());
            final List<String> keys = new ArrayList<>();
            final Iterator<String> names = shared.get("reading").propertyNames().iterator();
            while (names.hasNext()) {
                keys.add(names.next());
            }
            assertEquals("[id, state, origin, models, ratio, count]", keys.toString());
            assertEquals(443, shared.at("/reading/origin/ports/1").intValue());
            assertTrue(shared.get("reading").get("origin").get("probe").isNull());
            assertNull(shared.get("reading").get("origin").get("absent"));
            assertEquals(VariantValue.ofNode(plain), VariantValue.ofNode(shared));
            assertEquals(VariantValue.ofNode(plain).hashCode(), VariantValue.ofNode(shared).hashCode());
            assertEquals(VariantValue.ofNode(plain).text(), VariantValue.ofNode(shared).text());
            assertEquals(0, VariantValue.ofNode(plain).compareTo(VariantValue.ofNode(shared)));
        }
    }

    private static void assertRefused(final Executable change) {
        final IllegalStateException refused = assertThrows(IllegalStateException.class, change);
        assertTrue(refused.getMessage().contains("is read alone: a change is made in a copy of it"),
            refused.getMessage());
    }

    @Test
    public void aSharedObjectRefusesEveryChange() {
        final SharedObjects table = table();
        final ObjectNode origin = (ObjectNode) document(table, 1).get("reading").get("origin");
        final String before = origin.toString();
        assertRefused(new Executable() {
            @Override
            public void execute() {
                origin.put("vendor", "another");
            }
        });
        assertRefused(new Executable() {
            @Override
            public void execute() {
                origin.put("added", 1);
            }
        });
        assertRefused(new Executable() {
            @Override
            public void execute() {
                origin.set("probe", DoubleNode.valueOf(1.5));
            }
        });
        assertRefused(new Executable() {
            @Override
            public void execute() {
                origin.remove("vendor");
            }
        });
        assertRefused(new Executable() {
            @Override
            public void execute() {
                origin.removeAll();
            }
        });
        assertRefused(new Executable() {
            @Override
            public void execute() {
                origin.putNull("vendor");
            }
        });
        assertRefused(new Executable() {
            @Override
            public void execute() {
                final Iterator<Map.Entry<String, JsonNode>> members = origin.properties().iterator();
                members.next();
                members.remove();
            }
        });
        assertRefused(new Executable() {
            @Override
            public void execute() {
                origin.properties().iterator().next().setValue(DoubleNode.valueOf(2));
            }
        });
        assertRefused(new Executable() {
            @Override
            public void execute() {
                origin.withObject("/deeper").put("k", 1);
            }
        });
        assertEquals(before, origin.toString());
    }

    @Test
    public void aSharedArrayRefusesEveryChange() {
        final SharedObjects table = table();
        final ArrayNode ports = (ArrayNode) document(table, 1).get("reading").get("origin").get("ports");
        final String before = ports.toString();
        assertRefused(new Executable() {
            @Override
            public void execute() {
                ports.add(8080);
            }
        });
        assertRefused(new Executable() {
            @Override
            public void execute() {
                ports.set(0, 23);
            }
        });
        assertRefused(new Executable() {
            @Override
            public void execute() {
                ports.insert(0, 21);
            }
        });
        assertRefused(new Executable() {
            @Override
            public void execute() {
                ports.remove(1);
            }
        });
        assertRefused(new Executable() {
            @Override
            public void execute() {
                ports.removeAll();
            }
        });
        assertRefused(new Executable() {
            @Override
            public void execute() {
                ports.addAll(ports);
            }
        });
        assertRefused(new Executable() {
            @Override
            public void execute() {
                final Iterator<JsonNode> elements = ports.values().iterator();
                elements.next();
                elements.remove();
            }
        });
        assertRefused(new Executable() {
            @Override
            public void execute() {
                ((ObjectNode) ports.get(2)).put("kind", "udp");
            }
        });
        assertEquals(before, ports.toString());
        assertEquals(3, ports.size());
    }

    @Test
    public void aCopyOfASharedPartIsChangedAndLeavesEveryHolderAsItWas() {
        final SharedObjects table = table();
        final JsonNode first = document(table, 1);
        final JsonNode second = document(table, 2);
        final String before = second.toString();
        final ObjectNode copy = (ObjectNode) first.get("reading").get("origin").deepCopy();
        assertFalse(SharedObjects.isShared(copy));
        copy.put("vendor", "another");
        copy.remove("probe");
        ((ArrayNode) copy.get("ports")).add(8080);
        ((ObjectNode) copy.get("ports").get(2)).put("kind", "udp");
        assertEquals("{\"vendor\":\"another\",\"ports\":[22,443,{\"kind\":\"udp\",\"open\":true},8080]}",
            copy.toString());
        assertEquals(before, second.toString());
        assertSame(first.get("reading").get("origin"), second.get("reading").get("origin"));
        assertEquals("{\"vendor\":\"acme\",\"probe\":null,\"ports\":[22,443,{\"kind\":\"tcp\",\"open\":true}]}",
            first.get("reading").get("origin").toString());
        // A document read to be kept is read alone from its top down, wherever nothing in it stands in the way.
        assertTrue(SharedObjects.isShared(first.get("reading")));
        assertTrue(SharedObjects.isShared(first));
    }

    private static void assertSharedParts(final boolean expected, final String left, final String right) {
        final SharedObjects table = table();
        final JsonNode first = table.share(read("{\"id\":1,\"part\":" + left + "}"));
        final JsonNode second = table.share(read("{\"id\":2,\"part\":" + right + "}"));
        assertEquals(expected, first.get("part") == second.get("part"), left + " and " + right);
        assertEquals(left.replace(" ", ""), first.get("part").toString());
        assertEquals(right.replace(" ", ""), second.get("part").toString());
    }

    @Test
    public void onlyPartsThatAreMemberForMemberTheSameAreOne() {
        assertSharedParts(true, "{\"a\":1,\"b\":\"x\",\"c\":null,\"d\":true}", "{\"a\":1,\"b\":\"x\",\"c\":null,\"d\":true}");
        assertSharedParts(true, "{\"a\":1.50}", "{\"a\":1.50}");
        assertSharedParts(true, "[1,\"x\",null,[2,3],{}]", "[1,\"x\",null,[2,3],{}]");
        assertSharedParts(true, "{}", "{}");
        assertSharedParts(true, "{\"a\":12345678901234567890123}", "{\"a\":12345678901234567890123}");
        // Another order of the keys, another kind or spelling of a number, another value: two parts.
        assertSharedParts(false, "{\"a\":1,\"b\":2}", "{\"b\":2,\"a\":1}");
        assertSharedParts(false, "{\"a\":1.5}", "{\"a\":1.50}");
        assertSharedParts(false, "{\"a\":1}", "{\"a\":1.0}");
        assertSharedParts(false, "{\"a\":1}", "{\"a\":\"1\"}");
        assertSharedParts(false, "{\"a\":1}", "{\"a\":3000000000}");
        assertSharedParts(false, "{\"a\":null}", "{\"a\":false}");
        assertSharedParts(false, "{\"a\":null}", "{}");
        assertSharedParts(false, "[1,2]", "[2,1]");
        assertSharedParts(false, "[1,2]", "[1,2,null]");
        assertSharedParts(false, "{\"a\":{\"b\":1}}", "{\"a\":{\"b\":2}}");
        assertSharedParts(false, "{\"a\":\"x\"}", "{\"a\":\"X\"}");
    }

    @Test
    public void aValueOfAnotherKindKeepsWhatHoldsItWithItsDocument() {
        final SharedObjects table = table();
        final List<JsonNode> kept = new ArrayList<>();
        for (int row = 0; row < 2; row++) {
            final ObjectNode document = (ObjectNode) read("""
                {"plain":{"k":"v"},"float":{"inner":{"k":"v"},"x":0},"typed":{"inner":[1,2],"x":0},
                 "undefined":[{"k":"v"},0]}""");
            ((ObjectNode) document.get("float")).set("x", DoubleNode.valueOf(1.5));
            ((ObjectNode) document.get("typed")).set("x", new UuidTextNode("123e4567-e89b-12d3-a456-426614174000"));
            ((ArrayNode) document.get("undefined")).set(1, VariantUndefined.node());
            kept.add(table.share(document));
        }
        final JsonNode first = kept.get(0);
        final JsonNode second = kept.get(1);
        assertSame(first.get("plain"), second.get("plain"));
        // The object that holds a float, a typed value or an undefined is each document's own, and changes still;
        // what it holds alike below is shared all the same.
        assertNotSame(first.get("float"), second.get("float"));
        assertNotSame(first.get("typed"), second.get("typed"));
        assertNotSame(first.get("undefined"), second.get("undefined"));
        assertFalse(SharedObjects.isShared(first.get("float")));
        assertFalse(SharedObjects.isShared(first));
        assertSame(first.get("float").get("inner"), second.get("float").get("inner"));
        assertSame(first.get("typed").get("inner"), second.get("typed").get("inner"));
        assertSame(first.get("undefined").get(0), second.get("undefined").get(0));
        assertSame(first.get("plain"), first.get("float").get("inner"));
        ((ObjectNode) first.get("float")).put("x", 2);
        assertEquals(1.5, second.get("float").get("x").doubleValue());
    }

    @Test
    public void anObjectWhoseKeysNoShapeHoldsStaysWithItsDocument() {
        final SharedObjects table = table();
        final StringBuilder wide = new StringBuilder("{");
        for (int key = 0; key <= ObjectShape.MAX_KEYS; key++) {
            wide.append(key > 0 ? "," : "").append("\"k").append(key).append("\":{\"k\":\"v\"}");
        }
        wide.append('}');
        final JsonNode first = table.share(read("{\"wide\":" + wide + "}"));
        final JsonNode second = table.share(read("{\"wide\":" + wide + "}"));
        assertFalse(CompactNodes.isShaped(first.get("wide")));
        assertNotSame(first.get("wide"), second.get("wide"));
        assertNotSame(first, second);
        assertSame(first.get("wide").get("k0"), second.get("wide").get("k64"));
        ((ObjectNode) first.get("wide")).put("k0", 1);
        assertEquals("{\"k\":\"v\"}", second.get("wide").get("k0").toString());
        assertEquals(first.get("wide").get("k1"), second.get("wide").get("k1"));
    }

    @Test
    public void theTableNeverHoldsMoreThanItsPlaces() {
        final SharedObjects table = new SharedObjects(8, 1 << 20);
        final JsonNode first = table.share(read("{\"n\":0}"));
        assertSame(first, table.share(read("{\"n\":0}")));
        final List<JsonNode> held = new ArrayList<>();
        for (int n = 1; n <= 500; n++) {
            held.add(table.share(read("{\"n\":" + n + "}")));
            assertTrue(table.entries() <= 8, "after " + n + ": " + table.entries());
        }
        assertEquals(8, table.entries());
        // The part put out of its place is still the part its documents hold, frozen as it was; the same text
        // read now is another part, as the table no longer finds the first.
        assertTrue(SharedObjects.isShared(first));
        assertEquals("{\"n\":0}", first.toString());
        final JsonNode again = table.share(read("{\"n\":0}"));
        assertNotSame(first, again);
        assertEquals(first, again);
        assertSame(again, table.share(read("{\"n\":0}")));
        int found = 0;
        for (int n = 1; n <= 500; n++) {
            found += table.share(read("{\"n\":" + n + "}")) == held.get(n - 1) ? 1 : 0;
        }
        // Reading them again in the same order puts each out before it is asked for, but for the last of them.
        assertTrue(found <= 8, String.valueOf(found));
        assertEquals(8, table.entries());
    }

    @Test
    public void theTableNeverCountsMoreBytesThanItsBound() {
        final long bound = 16 * 1024;
        final SharedObjects table = new SharedObjects(1 << 12, bound);
        long most = 0;
        for (int n = 0; n < 2000; n++) {
            final JsonNode part = table.share(read("{\"name\":\"a name of some length " + n + "\",\"n\":" + n + "}"));
            assertTrue(SharedObjects.isShared(part));
            assertTrue(table.bytes() <= bound, "after " + n + ": " + table.bytes());
            most = Math.max(most, table.bytes());
        }
        assertTrue(table.letGo() >= 10, String.valueOf(table.letGo()));
        assertTrue(most > bound / 2, String.valueOf(most));
        assertTrue(table.entries() < 2000 / 10, String.valueOf(table.entries()));
        // A part that would count more than a share of the bound by itself is not shared, and changes still.
        final StringBuilder large = new StringBuilder("{\"text\":\"");
        for (int i = 0; i < 400; i++) {
            large.append('x');
        }
        large.append("\"}");
        final long before = table.bytes();
        final JsonNode first = table.share(read(large.toString()));
        final JsonNode second = table.share(read(large.toString()));
        assertNotSame(first, second);
        assertFalse(SharedObjects.isShared(first));
        assertEquals(before, table.bytes());
        ((ObjectNode) first).put("text", "y");
        assertEquals(large.toString(), second.toString());
    }

    @Test
    public void whatAPartCountsIsTheSameWheneverItIsAsked() {
        final SharedObjects table = table();
        final JsonNode document = document(table, 1);
        final long counted = SharedObjects.bytesOf(document);
        assertEquals(counted, SharedObjects.bytesOf(document(table, 1)));
        assertTrue(counted > SharedObjects.bytesOf(document.get("reading").get("origin")));
        assertEquals(table.bytes(), SharedObjects.bytesOf(document) + SharedObjects.bytesOf(document.get("reading"))
            + SharedObjects.bytesOf(document.get("reading").get("origin"))
            + SharedObjects.bytesOf(document.get("reading").get("origin").get("ports"))
            + SharedObjects.bytesOf(document.get("reading").get("origin").get("ports").get(2))
            + SharedObjects.bytesOf(document.get("reading").get("models"))
            + SharedObjects.bytesOf(document.get("reading").get("models").get("b")));
    }

    @Test
    public void loadersBesideOneAnotherShareWhatTheyReadAndReadWhatTheyWrote() throws InterruptedException {
        final SharedObjects table = new SharedObjects(64, 64 * 1024);
        final int threads = 6;
        final int rounds = 3000;
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final List<Thread> loaders = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int seed = t;
            final Thread loader = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        final Random random = new Random(seed);
                        for (int round = 0; round < rounds; round++) {
                            final String text = String.format(DOCUMENT, random.nextInt(40), random.nextInt(5));
                            final JsonNode shared = table.share(read(text));
                            if (!shared.toString().equals(PLAIN.readTree(text).toString())
                                    || !SharedObjects.isShared(shared.get("reading").get("origin"))) {
                                throw new AssertionError(text + " read as " + shared);
                            }
                        }
                    } catch (final Throwable thrown) {
                        failure.compareAndSet(null, thrown);
                    }
                }
            });
            loaders.add(loader);
            loader.start();
        }
        for (final Thread loader : loaders) {
            loader.join();
        }
        assertNull(failure.get(), String.valueOf(failure.get()));
        assertTrue(table.entries() <= 64, String.valueOf(table.entries()));
        assertTrue(table.bytes() <= 64 * 1024, String.valueOf(table.bytes()));
        assertTrue(table.found() > threads * rounds, String.valueOf(table.found()));
    }

    @Test
    public void aTreeOfAnotherReaderIsLeftAsItIs() {
        final SharedObjects table = table();
        final JsonNode first = table.share(PLAIN.readTree(String.format(DOCUMENT, 1, 1)));
        final JsonNode second = table.share(PLAIN.readTree(String.format(DOCUMENT, 1, 1)));
        assertNotSame(first, second);
        assertNotSame(first.get("reading").get("origin"), second.get("reading").get("origin"));
        assertFalse(SharedObjects.isShared(first.get("reading").get("origin")));
        assertEquals(0, table.entries());
        ((ObjectNode) first.get("reading").get("origin")).put("vendor", "another");
        assertEquals("acme", second.get("reading").get("origin").get("vendor").stringValue());
    }

    @Test
    public void sharingIsSwitchedOffAndOn() {
        final boolean before = SharedObjects.sharing(false);
        try {
            final JsonNode first = SharedObjects.kept(read("{\"switched\":{\"off\":[1,2,3]}}"));
            final JsonNode second = SharedObjects.kept(read("{\"switched\":{\"off\":[1,2,3]}}"));
            assertNotSame(first, second);
            assertFalse(SharedObjects.isShared(first));
            SharedObjects.sharing(true);
            final JsonNode third = SharedObjects.kept(read("{\"switched\":{\"off\":[1,2,3]}}"));
            assertSame(third, SharedObjects.kept(read("{\"switched\":{\"off\":[1,2,3]}}")));
            assertTrue(SharedObjects.isShared(third.get("switched").get("off")));
        } finally {
            SharedObjects.sharing(before);
        }
    }
}
