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
package dev.frostlake.storage;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A row's values: replaced in place through the row or its view, never added or removed, and held apart from the
 *  caller's list or array. */
public class RowValuesTest {

    @Test
    public void aValueIsReplacedThroughTheView() {
        final Row row = new Row(1L, "a");
        row.getValues().set(1, "b");
        assertEquals("b", row.getValue(1));
        row.setValue(0, 2L);
        assertEquals(Arrays.<Object>asList(2L, "b"), row.getValues());
    }

    @Test
    public void noValueIsAddedOrRemoved() {
        final Row row = new Row(1L, "a");
        assertThrows(UnsupportedOperationException.class, new Executable() {
            @Override
            public void execute() {
                row.getValues().add("c");
            }
        });
        assertThrows(UnsupportedOperationException.class, new Executable() {
            @Override
            public void execute() {
                row.getValues().remove(0);
            }
        });
        assertEquals(2, row.size());
    }

    @Test
    public void theCallersValuesStayTheirs() {
        final List<Object> list = new ArrayList<>(Arrays.<Object>asList(1L, "a"));
        final Row fromList = new Row(list);
        list.set(0, 9L);
        assertEquals(1L, fromList.getValue(0));
        final Object[] array = {1L, "a"};
        final Row fromArray = new Row(array);
        array[0] = 9L;
        assertEquals(1L, fromArray.getValue(0));
        final Row copy = fromArray.copy();
        copy.setValue(0, 3L);
        assertEquals(1L, fromArray.getValue(0));
    }

    @Test
    public void rowsCompareHashAndPrintAsTheirValueLists() {
        final List<Object> values = Arrays.<Object>asList(1L, null, "a");
        final Row row = Row.of(new ArrayList<>(values));
        assertEquals(new Row(values), row);
        assertNotEquals(new Row(1L, null, "b"), row);
        assertEquals(Objects.hash(values), row.hashCode());
        assertEquals(values.toString(), row.toString());
    }
}
