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
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a semi-structured value holds: one made from a tree keeps the tree and no long text beside it, whatever is
 * asked of it, and answers its text, its display, its equality and its hash as a value that holds both.
 */
public class VariantValueHeldFormTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static ObjectNode document(final int row) {
        final ObjectNode document = JsonNodeFactory.instance.objectNode();
        document.put("id", "reading-" + row);
        document.put("state", "ACTIVE");
        final ObjectNode origin = document.putObject("origin");
        origin.put("vendor", "a vendor whose name is long enough to pass what a value keeps beside its tree");
        origin.putNull("probe");
        document.putArray("scores").add(1).add(2).add(row);
        return document;
    }

    private static final String TEXT_7 = "{\"id\":\"reading-7\",\"state\":\"ACTIVE\",\"origin\":{\"vendor\":\"a vendor"
        + " whose name is long enough to pass what a value keeps beside its tree\",\"probe\":null},"
        + "\"scores\":[1,2,7]}";

    @Test
    public void aValueMadeFromATreeHoldsTheTreeAloneWhateverIsAskedOfIt() {
        final ObjectNode tree = document(7);
        final VariantValue value = VariantValue.ofNode(tree);
        assertTrue(value.holdsTreeAlone());
        assertSame(tree, value.node());
        assertEquals(TEXT_7, value.text());
        assertEquals(TEXT_7, value.text());
        assertTrue(value.isJsonObject());
        assertTrue(value.isContainerValue());
        assertFalse(value.isJsonNull());
        assertEquals(VariantValue.of(TEXT_7), value);
        assertEquals(VariantValue.of(TEXT_7).hashCode(), value.hashCode());
        assertEquals(value.hashCode(), value.hashCode());
        assertEquals(0, value.compareTo(VariantValue.of(TEXT_7)));
        assertTrue(value.toString().contains("\"reading-7\""));
        assertEquals(VariantOrder.comparisonKey(tree), value.comparisonKey());
        assertTrue(value.holdsTreeAlone());
    }

    @Test
    public void aShortTextIsKeptOnceAsked() {
        final VariantValue value = VariantValue.ofNode(MAPPER.readTree("{\"a\":1}"));
        assertTrue(value.holdsTreeAlone());
        assertEquals("{\"a\":1}", value.text());
        assertFalse(value.holdsTreeAlone());
        assertSame(value.text(), value.text());
    }

    @Test
    public void aLongTextAskedAgainAtOnceIsTheOneMadeBefore() {
        final VariantValue value = VariantValue.ofNode(document(3));
        assertSame(value.text(), value.text());
        assertTrue(value.holdsTreeAlone());
    }

    @Test
    public void aValueMadeFromItsTextKeepsTheText() {
        final VariantValue value = VariantValue.of(TEXT_7);
        assertFalse(value.holdsTreeAlone());
        assertSame(TEXT_7, value.text());
        assertTrue(CompactNodes.isShaped(value.node()));
        assertSame(TEXT_7, value.text());
        assertSame(value.node(), value.node());
    }

    @Test
    public void twoValuesOfOneTreeAreEqualAndOfOneHash() {
        final ObjectNode tree = document(1);
        final VariantValue row = VariantValue.ofNode(tree);
        final VariantValue derived = VariantValue.ofNode(tree);
        assertEquals(row, derived);
        assertEquals(row.hashCode(), derived.hashCode());
        assertTrue(row.holdsTreeAlone());
        assertTrue(derived.holdsTreeAlone());
    }

    @Test
    public void equalTreesAreEqualValuesAndDifferentOnesAreNot() {
        final VariantValue one = VariantValue.ofNode(document(1));
        final VariantValue same = VariantValue.ofNode(document(1));
        final VariantValue other = VariantValue.ofNode(document(2));
        assertEquals(one, same);
        assertEquals(one.hashCode(), same.hashCode());
        assertNotEquals(one, other);
        final ObjectNode reordered = JsonNodeFactory.instance.objectNode();
        reordered.set("scores", document(1).get("scores"));
        reordered.set("origin", document(1).get("origin"));
        reordered.put("state", "ACTIVE");
        reordered.put("id", "reading-1");
        assertEquals(one, VariantValue.ofNode(reordered));
        assertEquals(one.hashCode(), VariantValue.ofNode(reordered).hashCode());
        assertTrue(one.holdsTreeAlone());
    }

    @Test
    public void aUuidInOneOfTwoValuesOfTheSameTextKeepsThemApart() {
        final ArrayNode typed = JsonNodeFactory.instance.arrayNode();
        typed.add(new UuidTextNode("123e4567-e89b-12d3-a456-426614174000"));
        final ArrayNode plain = JsonNodeFactory.instance.arrayNode();
        plain.add("123e4567-e89b-12d3-a456-426614174000");
        final VariantValue uuid = VariantValue.ofNode(typed);
        final VariantValue string = VariantValue.ofNode(plain);
        assertEquals(uuid.text(), string.text());
        assertNotEquals(uuid, string);
        assertEquals(uuid, VariantValue.ofNode(typed));
    }

    @Test
    public void theNullsReadAsTheirTextReads() {
        assertTrue(VariantValue.ofNode(NullNode.getInstance()).isJsonNull());
        assertTrue(VariantValue.of("null").isJsonNull());
        assertTrue(VariantValue.ofNode(MissingNode.getInstance()).isJsonNull());
        assertFalse(VariantValue.ofNode(VariantUndefined.node()).isJsonNull());
        assertFalse(VariantValue.ofNode(StringNode.valueOf("null")).isJsonNull());
        assertFalse(VariantValue.ofNode(JsonNodeFactory.instance.arrayNode()).isJsonNull());
        assertEquals("undefined", VariantValue.ofNode(VariantUndefined.node()).text());
        assertEquals("\"null\"", VariantValue.ofNode(StringNode.valueOf("null")).text());
    }

    @Test
    public void anXmlElementIsToldByItsFirstKeyAsByItsText() {
        final JsonNode element = MAPPER.readTree("{\"$\":\"text\",\"@\":\"root\"}");
        final VariantValue fromTree = VariantValue.ofNode(element);
        final VariantValue fromText = VariantValue.of("{\"$\":\"text\",\"@\":\"root\"}");
        assertEquals(fromText.toString(), fromTree.toString());
        assertEquals("<root>text</root>", fromTree.toString());
    }

    @Test
    public void aWrittenValueReadsBackWithItsTextAndItsMembersTypes() throws IOException, ClassNotFoundException {
        final ArrayNode typed = JsonNodeFactory.instance.arrayNode();
        typed.add(new UuidTextNode("123e4567-e89b-12d3-a456-426614174000"));
        typed.add(document(5));
        final VariantValue value = VariantValue.ofNode(typed);
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(value);
            out.writeObject(VariantValue.ofNode(document(6)));
        }
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            final VariantValue read = (VariantValue) in.readObject();
            assertEquals(value.text(), read.text());
            assertEquals(value, read);
            assertTrue(UuidTextNode.holds(read.node().get(0)));
            final VariantValue untyped = (VariantValue) in.readObject();
            assertFalse(untyped.holdsTreeAlone());
            assertEquals(VariantValue.ofNode(document(6)), untyped);
        }
    }
}
