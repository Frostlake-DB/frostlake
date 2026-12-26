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
 * A database's copy cannot be taken: something in it refers to what the copy cannot hold, as the account refuses a
 * refresh whose snapshot has dangling references. The secondary database is left as it was.
 */
public final class DanglingReferencesException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * @param message the refusal
     */
    public DanglingReferencesException(final String message) {
        super(message);
    }
}
