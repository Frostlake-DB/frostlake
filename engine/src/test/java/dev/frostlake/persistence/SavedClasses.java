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

import dev.frostlake.DatabaseEngine;

import java.io.IOException;
import java.io.ObjectStreamClass;
import java.io.ObjectStreamField;
import java.io.Serializable;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.net.URISyntaxException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Map;
import java.util.TreeMap;

/**
 * The classes whose objects an engine saves, found by looking: every serializable one of the snapshots, the types and
 * the values; every other of the engine's that says itself that it is serializable, since a cell or a default is held
 * as an Object, which tells nothing; and whatever of the engine's their saved fields hold. Elsewhere an enum, or a
 * class that is serializable for the collection or token it extends alone, is among them only if a saved field has it.
 */
final class SavedClasses {

    private final Map<String, Class<?>> found = new TreeMap<String, Class<?>>();

    /** Each by its name, with what a saved object of it is known by. */
    static Map<String, String> described() throws IOException, URISyntaxException {
        final SavedClasses saved = new SavedClasses();
        final Path classes = Paths.get(DatabaseEngine.class.getProtectionDomain().getCodeSource().getLocation()
            .toURI());
        Files.walkFileTree(classes.resolve("dev/frostlake"), new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(final Path file, final BasicFileAttributes attributes) throws IOException {
                final String name = classes.relativize(file).toString();
                if (name.endsWith(".class")) {
                    saved.look(name.substring(0, name.length() - ".class".length()).replace('/', '.')
                        .replace('\\', '.'));
                }
                return FileVisitResult.CONTINUE;
            }
        });
        final Map<String, String> described = new TreeMap<String, String>();
        for (final Map.Entry<String, Class<?>> each : saved.found.entrySet()) {
            described.put(each.getKey(), described(each.getValue()));
        }
        return described;
    }

    private void look(final String name) throws IOException {
        final Class<?> type;
        try {
            type = Class.forName(name, false, DatabaseEngine.class.getClassLoader());
        } catch (final ClassNotFoundException | LinkageError missing) {
            throw new IOException(name, missing);
        }
        final String place = type.getPackageName();
        if (place.equals("dev.frostlake.persistence") || place.equals("dev.frostlake.types")
                || place.equals("dev.frostlake.values") || !type.isEnum() && saysItIsSerializable(type)) {
            add(type);
        }
    }

    /** Whether a class, or one of the engine's it extends, implements the interface by its own word. */
    private static boolean saysItIsSerializable(final Class<?> type) {
        for (Class<?> at = type; at != null && at.getName().startsWith("dev.frostlake."); at = at.getSuperclass()) {
            for (final Class<?> implemented : at.getInterfaces()) {
                if (Serializable.class.isAssignableFrom(implemented)) {
                    return true;
                }
            }
        }
        return false;
    }

    private void add(final Type type) {
        if (type instanceof ParameterizedType) {
            for (final Type argument : ((ParameterizedType) type).getActualTypeArguments()) {
                add(argument);
            }
            add(((ParameterizedType) type).getRawType());
        } else if (type instanceof GenericArrayType) {
            add(((GenericArrayType) type).getGenericComponentType());
        } else if (type instanceof WildcardType) {
            add(((WildcardType) type).getUpperBounds()[0]);
        } else if (type instanceof Class) {
            add((Class<?>) type);
        }
    }

    private void add(final Class<?> type) {
        if (type.isArray()) {
            add(type.getComponentType());
            return;
        }
        if (!type.getName().startsWith("dev.frostlake.") || type.isInterface() || type.isAnonymousClass()
                || !Serializable.class.isAssignableFrom(type) || Throwable.class.isAssignableFrom(type)
                || found.put(type.getName(), type) != null) {
            return;
        }
        add(type.getSuperclass());
        for (final Field field : type.getDeclaredFields()) {
            if (!type.isEnum() && !Modifier.isStatic(field.getModifiers())
                    && !Modifier.isTransient(field.getModifiers())) {
                add(field.getGenericType());
            }
        }
    }

    private static String described(final Class<?> type) {
        final StringBuilder text = new StringBuilder();
        if (type.isEnum()) {
            text.append("enum");
            for (final Object constant : type.getEnumConstants()) {
                text.append(' ').append(((Enum<?>) constant).name());
            }
            return text.toString();
        }
        final ObjectStreamClass saved = ObjectStreamClass.lookup(type);
        text.append(hasItsNumberWrittenDown(type) ? "" : "NUMBER NOT WRITTEN DOWN ")
            .append(saved.getSerialVersionUID());
        for (final ObjectStreamField field : saved.getFields()) {
            text.append(' ').append(field.getName()).append(':').append(field.getType().getTypeName());
        }
        return text.toString();
    }

    private static boolean hasItsNumberWrittenDown(final Class<?> type) {
        for (final Field field : type.getDeclaredFields()) {
            if (field.getName().equals("serialVersionUID")) {
                return true;
            }
        }
        return false;
    }
}
