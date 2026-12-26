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

import java.io.IOException;

/**
 * The process {@link ServerDataDirectoryTest} starts: the standalone server with the arguments given to it, which
 * writes the port its server took to a file as {@link FailingServerProcess} does.
 */
public final class DataServerProcess {

    private DataServerProcess() {
    }

    public static void main(final String[] args) throws IOException {
        DatabaseHttpServer.main(args);
        FailingServerProcess.tell(FailingServerProcess.standalonePort());
    }
}
