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

import java.nio.file.Path;

/**
 * A file a GET downloads. Its encryption is the same for each request of the transfer, since the driver asks for an
 * object's metadata apart from its bytes.
 */
final class StageDownload {

    private final Path staged;
    private final String fileKey;
    private final String iv;

    /** @param staged the staged file */
    StageDownload(final Path staged) {
        this.staged = staged;
        this.fileKey = StageCipher.randomKey();
        this.iv = StageCipher.randomKey();
    }

    Path staged() {
        return staged;
    }

    String fileKey() {
        return fileKey;
    }

    String iv() {
        return iv;
    }
}
