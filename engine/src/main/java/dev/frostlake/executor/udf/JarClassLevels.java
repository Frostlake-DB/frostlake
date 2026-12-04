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

package dev.frostlake.executor.udf;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.tools.JavaFileObject;

/**
 * The class files of a routine's imported jars as the compiler of the routine's level reads them: one compiled for a
 * later Java than the routine's cannot be read, and the compiler reports it where the body first reaches the class,
 * with whatever follows from it (live-verified):
 *
 * <pre>
 *   /InlineCode.java:1: error: cannot access Helper
 *   class J { public static int run(int x) { return Helper.thrice(x); } }
 *                                                   ^
 *     bad class file: /home/udf/0/h.jar(/Helper.class)
 *       class file has wrong version 61.0, should be 55.0
 *       Please remove or make sure it appears in the correct subdirectory of the classpath.
 *   1 error
 * </pre>
 *
 * <p>The engine's own compiler reads such a class file, so each class file it reads from an imported jar is handed to
 * it with a version no compiler reads when the class is newer than the routine's level; the compiler then reports it
 * at the place, and with the consequences, the account's compiler does, and the report is given the class file's own
 * version and the level the routine's compiler reads.
 */
final class JarClassLevels {

    /** A class file's major version is its Java level and this: Java 11 writes 55. */
    private static final int CLASS_FILE_VERSION_OF_JAVA_ZERO = 44;

    /** The major version a class file too new for the routine is handed over with: one no compiler reads. */
    static final int UNREADABLE_MAJOR = 0xFFFF;

    /** The imported jars' URI prefixes, {@code jar:file:///…/a.jar!}. */
    private final List<String> jarPrefixes = new ArrayList<String>();

    /** The highest major version the routine's compiler reads. */
    private final int readable;

    /** Each class file handed over as unreadable, by its name in a report: its major and minor version. */
    private final Map<String, int[]> unreadable = new LinkedHashMap<String, int[]>();

    /**
     * @param jars    the jars the routine imports
     * @param release the release the body is compiled at
     */
    JarClassLevels(final List<File> jars, final int release) {
        for (final File jar : jars) {
            jarPrefixes.add("jar:" + jar.getAbsoluteFile().toPath().toUri() + "!");
        }
        this.readable = release + CLASS_FILE_VERSION_OF_JAVA_ZERO;
    }

    /** Whether a class file comes from one of the routine's imported jars. */
    boolean imports(final JavaFileObject file) {
        final String uri = file.toUri().toString();
        for (final String prefix : jarPrefixes) {
            if (uri.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * A class file's bytes as the routine's compiler is to read them: unchanged, or with an unreadable version when
     * the class is newer than the routine's level.
     *
     * @param name  the class file's name in a report
     * @param bytes the class file
     * @return the bytes to read
     */
    byte[] leveled(final String name, final byte[] bytes) {
        if (bytes.length < 8) {
            return bytes;
        }
        final int major = u2(bytes, 6);
        if (major <= readable) {
            return bytes;
        }
        synchronized (unreadable) {
            unreadable.put(name, new int[] {major, u2(bytes, 4)});
        }
        final byte[] copy = bytes.clone();
        copy[6] = (byte) (UNREADABLE_MAJOR >> 8);
        copy[7] = (byte) UNREADABLE_MAJOR;
        return copy;
    }

    /**
     * A report with each class file handed over as unreadable given its own version and the level the routine's
     * compiler reads, in place of the engine's compiler's.
     *
     * @param report the engine's compiler's report
     * @return the report
     */
    String reworded(final String report) {
        final int ownMajor = Runtime.version().feature() + CLASS_FILE_VERSION_OF_JAVA_ZERO;
        String text = report;
        synchronized (unreadable) {
            for (final Map.Entry<String, int[]> entry : unreadable.entrySet()) {
                final int minor = entry.getValue()[1];
                text = text.replace(
                    "class file has wrong version " + UNREADABLE_MAJOR + "." + minor + ", should be " + ownMajor + ".0",
                    "class file has wrong version " + entry.getValue()[0] + "." + minor + ", should be " + readable
                        + ".0");
            }
        }
        return text;
    }

    private static int u2(final byte[] bytes, final int at) {
        return (bytes[at] & 0xFF) << 8 | bytes[at + 1] & 0xFF;
    }
}
