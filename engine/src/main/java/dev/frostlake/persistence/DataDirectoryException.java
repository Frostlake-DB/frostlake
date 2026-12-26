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

/**
 * A data directory an engine cannot keep its data in: another process has it, it holds something else, the settings
 * around it contradict it. The message names the directory and says what to do; nothing was written.
 */
public class DataDirectoryException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    /**
     * @param message what stands in the way
     */
    public DataDirectoryException(final String message) {
        super(message);
    }

    /**
     * @param message what stands in the way
     * @param cause   what told it
     */
    public DataDirectoryException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
