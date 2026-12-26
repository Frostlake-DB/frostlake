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

package dev.frostlake.udf;

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import javax.tools.ToolProvider;

/**
 * An inline Java body at RUNTIME_VERSION 11 cannot read a class of an imported jar compiled for Java 17, whatever
 * package the class is in (live-verified): the compiler reports it where the body first reaches the class, at the name
 * the body uses or at the dot before it in a qualified name, and a single-type import of it leaves the name unknown to
 * the body's later uses. A jar that is no jar is reported before any of its neighbours' classes.
 */
public class JavaInlinePackagedLevelTest extends MeasuredCellsTestSupport {

    private static final String UNREADABLE = "class file has wrong version 61.0, should be 55.0 |     Please remove or "
        + "make sure it appears in the correct subdirectory of the classpath. | ";

    @TempDir
    Path work;

    @Test
    public void aPackagedClassOfANewerJavaIsUnreadable() throws IOException {
        putJars();
        assertCells(new String[][] {
            {"CREATE OR REPLACE FUNCTION j23p(x INT) RETURNS INT LANGUAGE JAVA RUNTIME_VERSION = '11' IMPORTS = "
                + "('@st23/h23.jar') HANDLER = 'J23p.run' AS 'class J23p { public static int run(int x) { return "
                + "Plain23.twice(x); } }'",
                "REFUSED Error while compiling source: /InlineCode.java:1: error: cannot access Plain23 | class J23p { "
                    + "public static int run(int x) { return Plain23.twice(x); } } |                                   "
                    + "                 ^ |   bad class file: /home/udf/0/h23.jar(/Plain23.class) |     " + UNREADABLE
                    + "1 error |  in function J23P with handler J23p.run"},
            {"CREATE OR REPLACE FUNCTION j23a(x INT) RETURNS INT LANGUAGE JAVA RUNTIME_VERSION = '11' IMPORTS = "
                + "('@st23/h23.jar') HANDLER = 'J23a.run' AS 'import acme.util.Helper23;\\nclass J23a { public static "
                + "int run(int x) { return Helper23.thrice(x); } }'",
                "REFUSED Error while compiling source: /InlineCode.java:1: error: cannot access Helper23 | import "
                    + "acme.util.Helper23; |                 ^ |   bad class file: "
                    + "/home/udf/0/h23.jar(/acme/util/Helper23.class) |     " + UNREADABLE + "/InlineCode.java:2: "
                    + "error: cannot find symbol | class J23a { public static int run(int x) { return "
                    + "Helper23.thrice(x); } } |                                                    ^ |   symbol:   "
                    + "variable Helper23 |   location: class J23a | 2 errors |  in function J23A with handler "
                    + "J23a.run"},
            {"CREATE OR REPLACE FUNCTION j23b(x INT) RETURNS INT LANGUAGE JAVA RUNTIME_VERSION = '11' IMPORTS = "
                + "('@st23/h23.jar') HANDLER = 'J23b.run' AS 'class J23b {\\n  public static int run(int x) {\\n    "
                + "return acme.util.Helper23.thrice(x);\\n  }\\n}'",
                "REFUSED Error while compiling source: /InlineCode.java:3: error: cannot access Helper23 |     return "
                    + "acme.util.Helper23.thrice(x); |                     ^ |   bad class file: "
                    + "/home/udf/0/h23.jar(/acme/util/Helper23.class) |     " + UNREADABLE + "1 error |  in function "
                    + "J23B with handler J23b.run"},
            {"CREATE OR REPLACE FUNCTION j23c(x INT) RETURNS INT LANGUAGE JAVA RUNTIME_VERSION = '11' IMPORTS = "
                + "('@st23/h23.jar') HANDLER = 'J23c.run' AS 'import acme.util.*;\\nclass J23c { public static int "
                + "run(int x) { return Helper23.thrice(x); } }'",
                "REFUSED Error while compiling source: /InlineCode.java:2: error: cannot access Helper23 | class "
                    + "J23c { public static int run(int x) { return Helper23.thrice(x); } } |                      "
                    + "                              ^ |   bad class file: "
                    + "/home/udf/0/h23.jar(/acme/util/Helper23.class) |     class file has wrong version 61.0, "
                    + "should be 55.0 |     Please remove or make sure it appears in the correct subdirectory of "
                    + "the classpath. | 1 error |  in function J23C with handler J23c.run"},
            {"CREATE OR REPLACE FUNCTION j23d(x INT) RETURNS INT LANGUAGE JAVA RUNTIME_VERSION = '11' IMPORTS = "
                + "('@st23/h23.jar') HANDLER = 'acme.util.J23d.run' AS 'package acme.util;\\nclass J23d { public "
                + "static int run(int x) { return Helper23.thrice(x); } }'",
                "REFUSED Error while compiling source: /InlineCode.java:2: error: cannot access Helper23 | class "
                    + "J23d { public static int run(int x) { return Helper23.thrice(x); } } |                      "
                    + "                              ^ |   bad class file: "
                    + "/home/udf/0/h23.jar(/acme/util/Helper23.class) |     class file has wrong version 61.0, "
                    + "should be 55.0 |     Please remove or make sure it appears in the correct subdirectory of "
                    + "the classpath. | 1 error |  in function J23D with handler acme.util.J23d.run"},
            {"CREATE OR REPLACE FUNCTION j23e(x INT) RETURNS INT LANGUAGE JAVA RUNTIME_VERSION = '11' IMPORTS = "
                + "('@st23/bad23.jar', '@st23/h23.jar') HANDLER = 'J23e.run' AS 'class J23e { public static int "
                + "run(int x) { return Plain23.twice(x); } }'",
                "REFUSED Error while compiling source: /InlineCode.java:1: error: cannot access unnamed package | "
                    + "class J23e { public static int run(int x) { return Plain23.twice(x); } } | ^ |   "
                    + "ZipException opening \"bad23.jar\": zip END header not found | 1 error |  in function J23E "
                    + "with handler J23e.run"},
            {"CREATE OR REPLACE FUNCTION j23f(x INT) RETURNS INT LANGUAGE JAVA RUNTIME_VERSION = '17' IMPORTS = "
                + "('@st23/h23.jar') HANDLER = 'J23f.run' AS 'import acme.util.Helper23;\\nclass J23f { public static "
                + "int run(int x) { return Helper23.thrice(x); } }'",
                "Function J23F successfully created."},
            {"SELECT j23f(5)",
                "15"},
        });
    }

    /** A Java 17 jar of a default-package class and a packaged one, and a file named as a jar that is not one. */
    private void putJars() throws IOException {
        final Path sources = Files.createDirectories(work.resolve("src"));
        final Path classes = Files.createDirectories(work.resolve("classes"));
        final Path plain = sources.resolve("Plain23.java");
        Files.write(plain, "public class Plain23 { public static int twice(int x) { return 2 * x; } }"
            .getBytes(StandardCharsets.UTF_8));
        final Path helper = sources.resolve("Helper23.java");
        Files.write(helper, ("package acme.util;\npublic class Helper23 { public static int thrice(int x) { return "
            + "3 * x; } }").getBytes(StandardCharsets.UTF_8));
        ToolProvider.getSystemJavaCompiler().run(null, null, null, "--release", "17", "-d", classes.toString(),
            plain.toString(), helper.toString());
        try (OutputStream file = Files.newOutputStream(work.resolve("h23.jar"));
             JarOutputStream packed = new JarOutputStream(file)) {
            packed.putNextEntry(new JarEntry("Plain23.class"));
            packed.write(Files.readAllBytes(classes.resolve("Plain23.class")));
            packed.closeEntry();
            packed.putNextEntry(new JarEntry("acme/util/Helper23.class"));
            packed.write(Files.readAllBytes(classes.resolve("acme/util/Helper23.class")));
            packed.closeEntry();
        }
        Files.write(work.resolve("bad23.jar"), "not a jar".getBytes(StandardCharsets.UTF_8));
        engine.execute("CREATE STAGE IF NOT EXISTS st23");
        engine.execute("PUT 'file://" + work.resolve("h23.jar") + "' @st23 AUTO_COMPRESS = FALSE OVERWRITE = TRUE");
        engine.execute("PUT 'file://" + work.resolve("bad23.jar") + "' @st23 AUTO_COMPRESS = FALSE OVERWRITE = TRUE");
    }
}
