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

package dev.frostlake.http;

import dev.frostlake.config.EngineConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.CountDownLatch;

/**
 * The process {@link ServerProcessExitTest} starts: a server whose listener ends of an Error at the first request it
 * answers (see {@link DispatcherFault}). Its argument is how the server is run - {@code main} for the standalone
 * server as its launch script runs it, {@code hang} for a server that ends its process on a failure like that one
 * while a shutdown hook of the process never returns.
 *
 * <p>The server takes a free port itself and holds it from then on, and the process writes that port to
 * {@link #PORT_FILE} in its working directory once the server listens. A port the test picked beforehand would be
 * nobody's until the server took it, and any other server on the machine could take it meanwhile and answer in this
 * one's place.
 */
public final class FailingServerProcess {

    /** The exit's grace in the {@code hang} run, short so the test is. */
    static final long HANG_GRACE_MILLIS = 300L;

    /** The file the process writes its server's port to, whole or not at all. */
    static final String PORT_FILE = "port.txt";

    /** How the name of a server's group of listener threads starts; the port the server took ends it. */
    private static final String LISTENERS = "frostlake-http-listeners-";

    /** Kept for the life of the process. */
    private static DispatcherFault armed;

    private FailingServerProcess() {
    }

    public static void main(final String[] args) throws IOException {
        armed = DispatcherFault.arm(LISTENERS, new OutOfMemoryError("Java heap space"));
        if ("main".equals(args[0])) {
            DatabaseHttpServer.main(new String[] {"0"});
            tell(standalonePort());
            return;
        }
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_HTTP_PORT, "0");
        final DatabaseHttpServer server = new DatabaseHttpServer(config);
        server.setFailureHandler(new ExitOnServerFailure(HANG_GRACE_MILLIS));
        final CountDownLatch never = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    never.await();
                } catch (final InterruptedException ignored) {
                    // The hook stands for one that cannot end.
                }
            }
        }));
        server.start();
        tell(server.getPort());
    }

    /**
     * The port the standalone server took, which keeps its server to itself: the group its listener's thread runs in
     * is named after the port (see ListenerThreads), and that thread runs from the server's start until the request
     * the test sends once it knows the port.
     */
    private static int standalonePort() {
        for (final Thread thread : Thread.getAllStackTraces().keySet()) {
            final ThreadGroup group = thread.getThreadGroup();
            if (group != null && group.getName().startsWith(LISTENERS)) {
                return Integer.parseInt(group.getName().substring(LISTENERS.length()));
            }
        }
        throw new IllegalStateException("no listener of a server runs in this process");
    }

    /** Writes the port where the test reads it; the file appears with the port in it, so a reader never sees half. */
    private static void tell(final int port) throws IOException {
        final Path written = Paths.get(PORT_FILE + ".part");
        Files.write(written, String.valueOf(port).getBytes(StandardCharsets.UTF_8));
        Files.move(written, Paths.get(PORT_FILE), StandardCopyOption.ATOMIC_MOVE);
    }
}
