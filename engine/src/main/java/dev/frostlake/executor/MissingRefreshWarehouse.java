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

package dev.frostlake.executor;

/**
 * A CREATE DYNAMIC TABLE naming a warehouse that is not there, {@code Warehouse 'NOWH' does not exist.} under a code of
 * its own (live-verified), where any other statement's missing warehouse reads as a missing object.
 */
public class MissingRefreshWarehouse extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** The error code a handler's SQLCODE and a client's driver read. */
    public static final int CODE = 90080;

    /** The SQLSTATE a handler and a client's driver read. */
    public static final String STATE = "22000";

    /**
     * @param refusal the refusal of the missing warehouse
     */
    MissingRefreshWarehouse(final RuntimeException refusal) {
        super(refusal.getMessage(), refusal);
    }
}
