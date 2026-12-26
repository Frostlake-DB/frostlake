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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import javax.tools.ForwardingJavaFileObject;
import javax.tools.JavaFileObject;

/** A class file of a routine's imported jar, read as the compiler of the routine's level reads it. */
final class LeveledClassFile extends ForwardingJavaFileObject<JavaFileObject> {

    private final JarClassLevels levels;

    LeveledClassFile(final JavaFileObject file, final JarClassLevels levels) {
        super(file);
        this.levels = levels;
    }

    /** The jar's own class file this one reads. */
    JavaFileObject original() {
        return fileObject;
    }

    @Override
    public InputStream openInputStream() throws IOException {
        final byte[] bytes;
        try (InputStream in = fileObject.openInputStream()) {
            bytes = in.readAllBytes();
        }
        return new ByteArrayInputStream(levels.leveled(fileObject.getName(), bytes));
    }

    @Override
    public String toString() {
        return fileObject.toString();
    }
}
