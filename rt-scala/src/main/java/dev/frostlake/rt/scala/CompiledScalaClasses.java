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

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * A class loader over the classes one Scala body compiled to, held as bytes: a handler's class and every class its
 * body defines beside it - a companion, a closure, a case class - which the handler loads as it first reaches them.
 * The files the compiler wrote are not needed once the bytes are read, so nothing a running handler may yet load
 * can be taken from under it.
 */
final class CompiledScalaClasses extends ClassLoader {

    private static final String CLASS_FILE = ".class";

    private final Map<String, byte[]> classes;

    /**
     * @param classes the body's classes by name
     * @param parent  the loader everything else is found by
     */
    CompiledScalaClasses(final Map<String, byte[]> classes, final ClassLoader parent) {
        super(parent);
        this.classes = classes;
    }

    /**
     * Reads the classes a compile wrote into a directory.
     *
     * @param dir the compile's output directory
     * @return each class's bytes by its name
     * @throws IOException when a class file cannot be read
     */
    static Map<String, byte[]> read(final Path dir) throws IOException {
        final Map<String, byte[]> read = new HashMap<String, byte[]>();
        collect(dir.toFile(), "", read);
        return Collections.unmodifiableMap(read);
    }

    private static void collect(final File dir, final String packageName, final Map<String, byte[]> into)
            throws IOException {
        final File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (final File child : children) {
            if (child.isDirectory()) {
                collect(child, packageName + child.getName() + '.', into);
            } else if (child.getName().endsWith(CLASS_FILE)) {
                final String simple = child.getName().substring(0, child.getName().length() - CLASS_FILE.length());
                into.put(packageName + simple, Files.readAllBytes(child.toPath()));
            }
        }
    }

    @Override
    protected Class<?> findClass(final String name) throws ClassNotFoundException {
        final byte[] bytes = classes.get(name);
        if (bytes == null) {
            throw new ClassNotFoundException(name);
        }
        return defineClass(name, bytes, 0, bytes.length);
    }
}
