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
package dev.frostlake.rt.js;

import org.graalvm.polyglot.HostAccess;

/** What the server answered a request of the page. */
public final class WorkbenchAnswer {

    private final int status;
    private final String body;

    WorkbenchAnswer(final int status, final String body) {
        this.status = status;
        this.body = body;
    }

    /** The HTTP status. */
    @HostAccess.Export
    public int status() {
        return status;
    }

    /** The body's text. */
    @HostAccess.Export
    public String body() {
        return body;
    }
}
