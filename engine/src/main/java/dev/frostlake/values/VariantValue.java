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

import dev.frostlake.functions.scalar.JsonKeywords;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamField;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * Runtime value of the SQL semi-structured family (VARIANT / OBJECT / ARRAY): its tree, its canonical JSON text,
 * or both.
 *
 * <p>A value holds what it was made from and makes the other when asked. One made from a tree keeps the tree and
 * no text beside it but a short one: a table of documents holds each once, and the text of a long value is made
 * again when it is read, the last few read being remembered (see {@link RecentVariantTexts}). One made from its
 * text keeps the text, and the tree too once it is read.
 *
 * <p>Equality, ordering and hashing are all over the canonical text — the
 * engine has always compared semi-structured values by their canonical JSON text (GROUP BY,
 * DISTINCT, joins, set operators), and this class preserves exactly those semantics while letting
 * strictly-typed callers (TYPEOF, GET, TO_JSON) know the value really is semi-structured rather
 * than a VARCHAR that happens to look like JSON. Producers canonicalize (sorted object keys,
 * descaled whole decimals) before wrapping; the text is stored verbatim here.
 */
public final class VariantValue implements Comparable<VariantValue>, Serializable {

    private static final long serialVersionUID = 1L;
    private static final JsonMapper MAPPER = JsonMapper.builder().nodeFactory(CompactNodes.factory())
        .enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

    /**
     * What a written value holds: the text, where the DECFLOATs of the tree sit, as
     * {@link DecfloatTextNode#placesIn} gives them, and the types of the members the text does not keep, as
     * {@link VariantMemberTypes} gives them. The last two are of the written form alone - the text spells a DECFLOAT
     * as the string of its digits, and the tree that knows it for one is not written - and are null where the tree
     * holds none, and in a value written before they were kept.
     */
    private static final ObjectStreamField[] serialPersistentFields = {
        new ObjectStreamField("text", String.class),
        new ObjectStreamField("decfloatPlaces", Object[].class),
        new ObjectStreamField("memberTypes", VariantMemberTypes.class),
    };

    /** The longest text and comparison key a value made from a tree keeps beside the tree. */
    static final int KEPT_TEXT = 64;

    /** The canonical text: of a value made from it, and a short or a very long one once it was asked for. */
    private String text;
    /**
     * The tree, parsed on first use where the value was made from its text. Queries that read one stored value beside
     * each other may each be the first: the reference is published whole, so a reader never follows it into a tree
     * another thread is still building. The text and the comparison key need no such care, a string is whole however
     * it is published.
     */
    private transient volatile JsonNode node;
    /** The comparison key, kept where it is short; a long one is made when two values of one hash are compared. */
    private transient String comparisonKey;
    /** The hash, zero until asked for: the comparison key's. */
    private transient int hash;

    private VariantValue(final String text) {
        this.text = text;
    }

    /** Wraps canonical JSON text; the caller guarantees it is valid, canonical JSON. */
    public static VariantValue of(final String canonicalText) {
        return new VariantValue(canonicalText);
    }

    /**
     * Wraps a parsed tree, which is left to the value: the caller changes it no more. Its (compact) JSON text is
     * made when it is asked for.
     */
    public static VariantValue ofNode(final JsonNode node) {
        final VariantValue v = new VariantValue(null);
        if (SharedObjects.FREEZES_HELD) {
            SharedObjects.freezeHeld(node);
        }
        v.node = node;
        return v;
    }

    /**
     * A STRING member read out of a semi-structured value: its plain text, except that text a bare string
     * could be mistaken for something else — a JSON null ({@code null}) or JSON structure (text starting
     * with {@code [} or <code>{</code>) — stays a VARIANT string, so it is never re-read as a JSON null or
     * parsed as an array/object downstream, and still coerces to its own text as a VARCHAR.
     *
     * @param node a textual node
     * @return the member's runtime value
     */
    public static Object ofStringMember(final JsonNode node) {
        final String text = node.asText();
        final String trimmed = text.trim();
        if ("null".equals(text) || trimmed.startsWith("[") || trimmed.startsWith("{")) {
            return ofNode(node);
        }
        return text;
    }

    /**
     * Wraps a parsed tree whose text is rendered only when it is asked for: an array too long to render at once, the
     * thousand million holes ARRAY_INSERT pads, still answers its size and its elements.
     *
     * @param node the tree
     * @return the variant
     */
    public static VariantValue ofNodeLazily(final JsonNode node) {
        final VariantValue v = new VariantValue(null);
        if (SharedObjects.FREEZES_HELD) {
            SharedObjects.freezeHeld(node);
        }
        v.node = node;
        return v;
    }

    /**
     * Writes the text and, where the tree holds a DECFLOAT, the places they sit, and the types of the members its
     * text does not keep (a double, a FLOAT, a DATE, a TIME, a timestamp, a BINARY, a VECTOR, a UUID), so a
     * checkpoint, a snapshot and a clone keep the members' type that a WAL replay, re-running the statements,
     * keeps by itself.
     */
    private void writeObject(final ObjectOutputStream out) throws IOException {
        final List<Object[]> places = node == null ? null : DecfloatTextNode.placesIn(node);
        final ObjectOutputStream.PutField fields = out.putFields();
        fields.put("text", text());
        fields.put("decfloatPlaces", places == null || places.isEmpty() ? null : places.toArray());
        fields.put("memberTypes", node == null ? null : VariantMemberTypes.of(node));
        out.writeFields();
    }

    /** Reads the text, the tree re-read at once with its DECFLOATs and its members' types put back where written. */
    private void readObject(final ObjectInputStream in) throws IOException, ClassNotFoundException {
        final ObjectInputStream.GetField fields = in.readFields();
        text = (String) fields.get("text", null);
        final Object[] decfloatPlaces = (Object[]) fields.get("decfloatPlaces", null);
        final VariantMemberTypes memberTypes = (VariantMemberTypes) fields.get("memberTypes", null);
        if (decfloatPlaces == null && memberTypes == null) {
            return;
        }
        JsonNode tree = read(text);
        if (decfloatPlaces != null) {
            final List<Object[]> places = new ArrayList<>();
            for (final Object place : decfloatPlaces) {
                places.add((Object[]) place);
            }
            tree = DecfloatTextNode.restoredIn(tree, places);
        }
        if (memberTypes != null) {
            tree = memberTypes.restoredIn(tree);
        }
        node = tree;
    }

    /**
     * The tree a canonical text spells, its bare words read as what they stand for: an array's {@code undefined},
     * and a double's {@code NaN}, {@code Infinity} and {@code -Infinity} (see {@link VariantText}).
     */
    private static JsonNode read(final String text) {
        if (text.indexOf("NaN") < 0 && text.indexOf("Infinity") < 0) {
            return VariantUndefined.readTree(MAPPER, text);
        }
        final String normalized = JsonKeywords.normalize(text);
        final JsonNode tree = VariantUndefined.readTree(MAPPER, normalized);
        return JsonKeywords.mayHoldPlaceholder(normalized) ? JsonKeywords.restore(tree) : tree;
    }

    /** The canonical JSON text. */
    public String text() {
        final String held = text;
        if (held != null) {
            return held;
        }
        final String recent = RecentVariantTexts.of(this);
        if (recent != null) {
            return recent;
        }
        final String made = VariantText.canonical(node);
        if (made.length() <= KEPT_TEXT || !RecentVariantTexts.keep(this, made)) {
            text = made;
        }
        return made;
    }

    /**
     * Whether the value holds its tree and no text beside it: the text is made when it is asked for.
     *
     * @return whether the tree alone is held
     */
    public boolean holdsTreeAlone() {
        return text == null && node != null;
    }

    /**
     * About how many bytes of the heap the value takes as it is held: its text and its tree, whichever there are.
     * Neither is made for the asking.
     *
     * @return the bytes, a tree shared with other values counted in full
     */
    public long heldBytes() {
        final String heldText = text;
        final JsonNode heldTree = node;
        return 32 + (heldText == null ? 0 : 40 + heldText.length()) + (heldTree == null ? 0 : VariantSize.of(heldTree));
    }

    /** The parsed tree (parsed on first access; re-parsed after deserialization). */
    public JsonNode node() {
        JsonNode tree = node;
        if (tree == null) {
            // The canonical text of an array holding a SQL NULL element carries Snowflake's bare
            // `undefined` token ([1,undefined,2]), which no JSON parser accepts on its own.
            tree = read(text);
            node = tree;
        }
        return tree;
    }

    /**
     * Whether another value holds the very thing this one holds, so that either stands for the other wherever it
     * is read: the same tree, or where neither has read its tree the same text. Two values that are equal may still
     * differ in what they print, a number's notation or an object's key order; two that hold the same do not.
     *
     * @param other another value
     * @return whether both hold one tree or one text
     */
    public boolean holdsSameAs(final VariantValue other) {
        if (other == this) {
            return true;
        }
        final JsonNode tree = node;
        final JsonNode theirs = other.node;
        if (tree != null || theirs != null) {
            return tree == theirs;
        }
        return text.equals(other.text);
    }

    public boolean isJsonObject() {
        return node().isObject();
    }

    public boolean isJsonArray() {
        return node().isArray();
    }

    /**
     * Whether the value is an array or an object, asked without making its text or reading its tree anew: a canonical
     * text opens with the bracket of its kind.
     */
    public boolean isContainerValue() {
        if (text != null) {
            return !text.isEmpty() && (text.charAt(0) == '[' || text.charAt(0) == '{');
        }
        return node != null && node.isContainer();
    }

    /** A VARIANT JSON null (the text {@code null}) — distinct from SQL NULL. */
    public boolean isJsonNull() {
        final String held = text;
        if (held != null) {
            return "null".equals(held);
        }
        // An array, an object, a string, a number and a boolean never print as null; what is left is asked its text.
        final JsonNode tree = node;
        return !tree.isContainer() && !tree.isString() && !tree.isNumber() && !tree.isBoolean()
            && "null".equals(text());
    }

    /**
     * Whether the canonical text opens as an XML element's does, <code>{"$":</code>, asked of the tree where no text
     * is held: an object whose first key is {@code $}.
     */
    private boolean mightBeXml() {
        final String held = text;
        if (held != null) {
            return XmlVariants.mightBeXmlText(held);
        }
        final JsonNode tree = node;
        if (!tree.isObject() || tree.isEmpty()) {
            return false;
        }
        return "$".equals(tree.propertyNames().iterator().next());
    }

    @Override
    public String toString() {
        // Snowflake renders an XML-shaped variant as XML text wherever the value is stringified
        // (display, ::VARCHAR, TO_VARCHAR); that form stays compact, as TO_XML does. The shape test
        // is structural, so gate on the cheap canonical-text prefix before parsing.
        if (mightBeXml() && XmlVariants.isXmlElement(node())) {
            return XmlVariants.compactXml(node());
        }
        // A variant holding a STRING displays its CONTENT when read as a whole value — live prints
        // cdefg, not "cdefg", and LENGTH counts 5 — while a container member keeps its JSON quotes.
        // The display is genuinely ambiguous with a value that LOOKS structural and live accepts
        // that: TYPEOF and variant comparison separate them, never the rendering. Comparisons,
        // hashing and every JSON-consuming subsystem read text(), which keeps the quoted canonical.
        if (node().isTextual()) {
            return node().asText();
        }
        // Everything else displays at the session's JSON_INDENT, a DOUBLE inside a container in the
        // account's fifteen-decimal form. A whole-value number keeps its own spelling here, the same
        // reading a whole-value string gets above; the client surfaces (the driver's getString and the
        // HTTP wire) spell it the account's way themselves. Equality, ordering and hashing all stay on
        // the canonical compact text, which is what text() returns.
        final JsonNode tree = node();
        final String displayed = tree.isArray() || tree.isObject() ? VariantJsonText.displayTextOf(this) : null;
        if (displayed == null && VariantJsonFormat.laysOut(tree)) {
            // Laid out across lines from the tree: the compact text is not read.
            return VariantJsonFormat.render(tree, null);
        }
        return VariantJsonFormat.render(tree, displayed != null ? displayed : text());
    }

    /**
     * The key two variants share exactly when they compare equal — numbers by value whatever their
     * notation, objects whatever their key order — see {@link VariantOrder#comparisonKey}.
     */
    public String comparisonKey() {
        final String held = comparisonKey;
        if (held != null) {
            return held;
        }
        final String made = VariantOrder.comparisonKey(node());
        if (made.length() <= KEPT_TEXT) {
            comparisonKey = made;
        }
        return made;
    }

    @Override
    public boolean equals(final Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof VariantValue)) {
            return false;
        }
        final VariantValue that = (VariantValue) other;
        final JsonNode tree = node;
        if (tree != null && tree == that.node) {
            // One tree read by two values, a row and the row derived from it: the same text and the same key.
            return true;
        }
        // The same text is the same value unless a UUID sits in either: it prints as the string of its
        // text and still differs from it, which only the comparison key tells.
        if (text().equals(that.text()) && !holdsUuid() && !that.holdsUuid()) {
            return true;
        }
        return comparisonKey().equals(that.comparisonKey());
    }

    /**
     * Whether a UUID, a DECFLOAT or a typed scalar (a DATE, TIME, timestamp or BINARY) sits anywhere in this value,
     * each printing as the string of its text; a value read back from its text holds none of them.
     */
    private boolean holdsUuid() {
        return node != null && (UuidTextNode.anywhereIn(node) || DecfloatTextNode.anywhereIn(node)
            || TypedScalarNode.anywhereIn(node));
    }

    @Override
    public int hashCode() {
        int held = hash;
        if (held == 0) {
            held = comparisonKey().hashCode();
            hash = held;
        }
        return held;
    }

    /** The account's VARIANT order — by kind, then within the kind; see {@link VariantOrder}. */
    @Override
    public int compareTo(final VariantValue other) {
        return VariantOrder.compare(node(), other.node());
    }

    /**
     * The order a sort puts two variants in: {@link #compareTo}, made total where a double meets an exact number
     * it rounds to — see {@link VariantOrder#sortOrder}.
     *
     * @param other the other variant
     * @return negative, zero or positive
     */
    public int sortOrder(final VariantValue other) {
        return VariantOrder.sortOrder(node(), other.node());
    }
}
