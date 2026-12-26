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
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.IntNode;
import tools.jackson.databind.node.StringNode;

import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The members of an object held by a shared shape answer as a linked map of them does - order, replacement, removal,
 * views that write through, equality with any map of the same members - and objects of the same keys hold one shape.
 */
public class ShapedMembersTest {

    private static ShapedMembers members(final String... keys) {
        final ShapedMembers members = new ShapedMembers();
        for (int i = 0; i < keys.length; i++) {
            members.put(keys[i], IntNode.valueOf(i));
        }
        return members;
    }

    private static LinkedHashMap<String, JsonNode> linked(final String... keys) {
        final LinkedHashMap<String, JsonNode> members = new LinkedHashMap<>();
        for (int i = 0; i < keys.length; i++) {
            members.put(keys[i], IntNode.valueOf(i));
        }
        return members;
    }

    private static String[] keys(final String prefix, final int count) {
        final String[] keys = new String[count];
        for (int i = 0; i < count; i++) {
            keys[i] = prefix + i;
        }
        return keys;
    }

    @Test
    public void twoObjectsOfTheSameKeysHoldOneShape() {
        final ShapedMembers first = members("shape_a", "shape_b", "shape_c");
        final ShapedMembers second = members("shape_a", "shape_b", "shape_c");
        assertNotNull(first.shape());
        assertTrue(first.shape().isShared());
        assertSame(first.shape(), second.shape());
        assertSame(first.keySet().iterator().next(), second.keySet().iterator().next());
    }

    @Test
    public void theSameKeysInAnotherOrderAreAnotherShapeAndAnEqualMap() {
        final ShapedMembers first = new ShapedMembers();
        first.put("order_a", IntNode.valueOf(1));
        first.put("order_b", IntNode.valueOf(2));
        final ShapedMembers second = new ShapedMembers();
        second.put("order_b", IntNode.valueOf(2));
        second.put("order_a", IntNode.valueOf(1));
        assertNotSame(first.shape(), second.shape());
        assertEquals(first, second);
        assertEquals(first.hashCode(), second.hashCode());
        assertEquals("[order_b, order_a]", new ArrayList<>(second.keySet()).toString());
    }

    @Test
    public void membersKeepTheOrderTheyWereSetInAndAKeySetAgainKeepsItsPlace() {
        final ShapedMembers members = members("k1", "k2", "k3");
        assertEquals(IntNode.valueOf(1), members.put("k2", IntNode.valueOf(20)));
        assertNull(members.put("k4", IntNode.valueOf(4)));
        assertEquals("{k1=0, k2=20, k3=2, k4=4}", members.toString());
        assertEquals(4, members.size());
        assertEquals(IntNode.valueOf(20), members.get("k2"));
        assertNull(members.get("k5"));
        assertNull(members.get(Integer.valueOf(1)));
        assertTrue(members.containsKey("k4"));
        assertFalse(members.containsKey("k5"));
        assertTrue(members.containsValue(IntNode.valueOf(4)));
        assertFalse(members.containsValue(IntNode.valueOf(1)));
    }

    @Test
    public void itEqualsALinkedMapOfTheSameMembersBothWays() {
        final ShapedMembers shaped = members("eq_a", "eq_b", "eq_c");
        final LinkedHashMap<String, JsonNode> plain = linked("eq_a", "eq_b", "eq_c");
        assertEquals(plain, shaped);
        assertEquals(shaped, plain);
        assertEquals(plain.hashCode(), shaped.hashCode());
        assertEquals(plain.toString(), shaped.toString());
        assertEquals(plain.entrySet(), shaped.entrySet());
        assertEquals(plain.keySet(), shaped.keySet());
        assertEquals(new ArrayList<>(plain.values()), new ArrayList<>(shaped.values()));
        plain.put("eq_c", IntNode.valueOf(9));
        assertFalse(shaped.equals(plain));
        assertFalse(plain.equals(shaped));
        plain.remove("eq_c");
        assertFalse(shaped.equals(plain));
    }

    @Test
    public void aRemovedKeyLeavesTheOthersInOrderAndTheShapeOfThem() {
        final ShapedMembers members = members("rm_a", "rm_b", "rm_c");
        assertEquals(IntNode.valueOf(1), members.remove("rm_b"));
        assertNull(members.remove("rm_b"));
        assertNull(members.remove(Integer.valueOf(3)));
        assertEquals("{rm_a=0, rm_c=2}", members.toString());
        final ShapedMembers same = new ShapedMembers();
        same.put("rm_a", IntNode.valueOf(0));
        same.put("rm_c", IntNode.valueOf(2));
        assertSame(same.shape(), members.shape());
        members.put("rm_b", IntNode.valueOf(7));
        assertEquals("{rm_a=0, rm_c=2, rm_b=7}", members.toString());
        members.clear();
        assertTrue(members.isEmpty());
        assertEquals("{}", members.toString());
    }

    @Test
    public void theViewsWriteThrough() {
        final ShapedMembers members = members("v_a", "v_b", "v_c", "v_d");
        final Iterator<String> names = members.keySet().iterator();
        names.next();
        names.next();
        names.remove();
        assertEquals("{v_a=0, v_c=2, v_d=3}", members.toString());
        assertEquals("v_c", names.next());
        assertTrue(members.keySet().remove("v_a"));
        assertFalse(members.keySet().remove("v_a"));
        assertEquals("{v_c=2, v_d=3}", members.toString());
        for (final Map.Entry<String, JsonNode> member : members.entrySet()) {
            assertEquals(member.getValue(), member.setValue(StringNode.valueOf(member.getKey())));
        }
        assertEquals("{v_c=\"v_c\", v_d=\"v_d\"}", members.toString());
        final Iterator<JsonNode> values = members.values().iterator();
        values.next();
        values.remove();
        assertEquals("{v_d=\"v_d\"}", members.toString());
        assertTrue(members.entrySet().contains(Map.entry("v_d", StringNode.valueOf("v_d"))));
        assertFalse(members.entrySet().contains(Map.entry("v_d", StringNode.valueOf("x"))));
        members.values().clear();
        assertEquals(0, members.size());
    }

    @Test
    public void aKeySetWhileAViewIsReadRefusesTheViewsNextStep() {
        final ShapedMembers members = members("cm_a", "cm_b");
        final Iterator<String> names = members.keySet().iterator();
        names.next();
        members.put("cm_c", IntNode.valueOf(3));
        assertThrows(ConcurrentModificationException.class, new Executable() {
            @Override
            public void execute() {
                names.next();
            }
        });
        final Iterator<String> replaced = members.keySet().iterator();
        replaced.next();
        members.put("cm_a", IntNode.valueOf(9));
        assertEquals("cm_b", replaced.next());
    }

    @Test
    public void anObjectOfMoreKeysThanAShapeHoldsAnswersAsBefore() {
        final String[] many = keys("many_", ObjectShape.MAX_KEYS + 6);
        final ShapedMembers members = members(many);
        assertNull(members.shape());
        assertEquals(linked(many), members);
        assertEquals(linked(many).toString(), members.toString());
        assertEquals(IntNode.valueOf(ObjectShape.MAX_KEYS + 5), members.get("many_" + (ObjectShape.MAX_KEYS + 5)));
        assertEquals(IntNode.valueOf(3), members.remove("many_3"));
        assertEquals(ObjectShape.MAX_KEYS + 5, members.size());
        final List<String> names = new ArrayList<>(members.keySet());
        assertEquals("many_4", names.get(3));
        members.clear();
        members.put("many_0", IntNode.valueOf(0));
        assertNotNull(members.shape());
    }

    @Test
    public void aShapeOfManyKeysFindsEachOfThem() {
        final String[] many = keys("wide_", ObjectShape.MAX_KEYS);
        final ShapedMembers members = members(many);
        assertNotNull(members.shape());
        for (int i = 0; i < many.length; i++) {
            assertEquals(IntNode.valueOf(i), members.get(new String(many[i].toCharArray())));
        }
        assertNull(members.get("wide_" + many.length));
        assertEquals(linked(many), members);
    }

    @Test
    public void aNullKeyIsHeldAsALinkedMapHoldsIt() {
        final ShapedMembers members = members("n_a");
        assertNull(members.put(null, IntNode.valueOf(5)));
        assertNull(members.shape());
        assertEquals(IntNode.valueOf(5), members.get(null));
        assertEquals("{n_a=0, null=5}", members.toString());
    }

    @Test
    public void keysThatAreDataAfterAFixedOneStopSharingAndStillAnswer() {
        ShapedMembers last = null;
        for (int object = 0; object <= ObjectShape.MAX_FOLLOWERS; object++) {
            last = new ShapedMembers();
            last.put("fixed_then_data", IntNode.valueOf(1));
            last.put("data_key_" + object, IntNode.valueOf(object));
            assertEquals(IntNode.valueOf(object), last.get("data_key_" + object));
            assertEquals(2, last.size());
        }
        assertNull(last.shape());
        assertEquals("{fixed_then_data=1, data_key_" + ObjectShape.MAX_FOLLOWERS + "=" + ObjectShape.MAX_FOLLOWERS
            + "}", last.toString());
        assertNotNull(members("fixed_then_data", "data_key_0").shape());
    }

    @Test
    public void firstKeysThatAreDataAreLetGoAndTheKeysDocumentsShareAreLearnedAgain() {
        final ShapedMembers before = members("regular_a", "regular_b");
        for (int object = 0; object < ObjectShape.MAX_FIRST_KEYS + 10; object++) {
            final ShapedMembers dynamic = new ShapedMembers();
            dynamic.put("first_key_" + object, IntNode.valueOf(object));
            assertEquals(IntNode.valueOf(object), dynamic.get("first_key_" + object));
        }
        final ShapedMembers first = members("regular_a", "regular_b");
        final ShapedMembers second = members("regular_a", "regular_b");
        assertNotNull(first.shape());
        assertSame(first.shape(), second.shape());
        assertEquals(before, first);
        assertEquals("{regular_a=0, regular_b=1}", before.toString());
    }

    @Test
    public void moreShapesThanASchemaNeedsAreLetGoAndTheObjectsStillAnswer() {
        final int firstKeys = ObjectShape.MAX_SHAPES / (ObjectShape.MAX_FOLLOWERS * ObjectShape.MAX_FOLLOWERS) + 8;
        for (int first = 0; first < firstKeys; first++) {
            for (int second = 0; second < ObjectShape.MAX_FOLLOWERS; second++) {
                for (int third = 0; third < ObjectShape.MAX_FOLLOWERS; third++) {
                    final ShapedMembers members = new ShapedMembers();
                    members.put("many_shapes_" + first, IntNode.valueOf(first));
                    members.put("second_" + second, IntNode.valueOf(second));
                    members.put("third_" + third, IntNode.valueOf(third));
                    assertEquals(IntNode.valueOf(third), members.get("third_" + third));
                    assertEquals(IntNode.valueOf(second), members.get("second_" + second));
                    assertEquals(3, members.size());
                }
            }
        }
        final ShapedMembers first = members("after_many_a", "after_many_b", "after_many_c");
        final ShapedMembers second = members("after_many_a", "after_many_b", "after_many_c");
        assertNotNull(first.shape());
        assertSame(first.shape(), second.shape());
    }
}
