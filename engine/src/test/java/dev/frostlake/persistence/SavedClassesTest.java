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

package dev.frostlake.persistence;

import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The classes whose objects lie in users' data directories are those {@code released/saved-classes.txt} lists: their
 * serial numbers, their saved fields, an enum's constants. A class with no number written down gets one from whatever
 * it declares, a method included, and one whose number changed is refused by the next version's start.
 */
public class SavedClassesTest {

    private static Map<String, String> listed() throws IOException {
        final Map<String, String> listed = new TreeMap<String, String>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                SavedClassesTest.class.getResourceAsStream("/released/saved-classes.txt"), StandardCharsets.UTF_8))) {
            for (String line = in.readLine(); line != null; line = in.readLine()) {
                final int space = line.indexOf(' ');
                listed.put(line.substring(0, space), line.substring(space + 1));
            }
        }
        return listed;
    }

    /** What is wrong with a class, and what its author is to do; empty where nothing is. */
    static String complaint(final String name, final String listed, final String now) {
        final String list = "src/test/resources/released/saved-classes.txt";
        if (now != null && now.startsWith("NUMBER NOT WRITTEN DOWN")) {
            return name + " is saved in data directories and declares no serialVersionUID. Write "
                + (listed == null ? "one" : "down the one " + list + " has for it, " + listed.split(" ")[0] + "L,")
                + " as a private static final long.\n";
        }
        if (listed == null) {
            return name + " is new among the classes saved in data directories. Add this line to " + list + ":\n"
                + name + " " + now + "\n";
        }
        if (now == null) {
            return name + " is saved in data directories of earlier versions, which cannot be read without it. Keep it,"
                + " or have SavedObjectStream read what they hold.\n";
        }
        if (listed.equals(now)) {
            return "";
        }
        if (!listed.startsWith("enum") && !listed.split(" ")[0].equals(now.split(" ")[0])) {
            return name + " is saved in data directories under the number " + listed.split(" ")[0]
                + ", and with another those are refused. Set its serialVersionUID back to that.\n";
        }
        return name + " is saved in data directories and has changed. What an earlier version saved must still read: a"
            + " new field is null, 0 or false there, and a field or constant that went or has another type is lost or"
            + " refused. Once that is right, replace its line in " + list + ":\n" + name + " " + now + "\n";
    }

    @Test
    public void theSavedClassesAreThoseTheListHolds() throws IOException, URISyntaxException {
        final Map<String, String> listed = listed();
        final Map<String, String> now = SavedClasses.described();
        final StringBuilder complaints = new StringBuilder();
        for (final Map.Entry<String, String> each : now.entrySet()) {
            complaints.append(complaint(each.getKey(), listed.get(each.getKey()), each.getValue()));
        }
        for (final Map.Entry<String, String> each : listed.entrySet()) {
            if (!now.containsKey(each.getKey())) {
                complaints.append(complaint(each.getKey(), each.getValue(), null));
            }
        }
        assertEquals("", complaints.toString());
    }

    @Test
    public void aChangeIsToldWithWhatToDo() {
        final String list = "src/test/resources/released/saved-classes.txt";
        assertEquals("", complaint("A", "1 a:int", "1 a:int"));
        assertEquals("A is saved in data directories under the number 1, and with another those are refused. Set its"
            + " serialVersionUID back to that.\n", complaint("A", "1 a:int", "2 a:int"));
        assertEquals("A is saved in data directories and declares no serialVersionUID. Write down the one " + list
            + " has for it, 1L, as a private static final long.\n",
            complaint("A", "1 a:int", "NUMBER NOT WRITTEN DOWN 5 a:int"));
        assertEquals("A is new among the classes saved in data directories. Add this line to " + list
            + ":\nA 1 a:int\n",
            complaint("A", null, "1 a:int"));
        assertEquals("A is saved in data directories of earlier versions, which cannot be read without it. Keep it, or"
            + " have SavedObjectStream read what they hold.\n", complaint("A", "enum X", null));
        assertEquals("A is saved in data directories and has changed. What an earlier version saved must still read: a"
            + " new field is null, 0 or false there, and a field or constant that went or has another type is lost or"
            + " refused. Once that is right, replace its line in " + list + ":\nA enum X\n",
            complaint("A", "enum X Y", "enum X"));
    }
}
