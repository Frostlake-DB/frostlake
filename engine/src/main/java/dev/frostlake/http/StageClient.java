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

/** How a login's driver reaches the files of a PUT and a GET (see {@link SnowflakeFileTransfer}). */
enum StageClient {

    /** Through the stage's own directory, on the file system the driver shares with the server. */
    LOCAL,

    /** Through the server's object store, as the driver's {@code S3} stage type. */
    S3,

    /**
     * Through the server's object store, as the driver's {@code GCS} stage type: each file's address made by the driver
     * from the endpoint it is given, whatever its scheme.
     */
    GCS,

    /**
     * A PUT through the stage's directory and a GET through the server's object store, as the driver's {@code GCS}
     * stage type with an address written out for each file: a driver that puts {@code https://} before every endpoint
     * reaches a server over plain HTTP by such an address alone, and downloads nothing from a directory.
     */
    GCS_DOWNLOADS
}
