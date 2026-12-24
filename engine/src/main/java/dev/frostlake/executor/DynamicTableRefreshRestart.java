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
 * A refresh of a dynamic table that let the engine go while it computed finds, holding it again, that what it was
 * asked to refresh is no longer what the catalog holds or reads what it read: the table was dropped, replaced or
 * moved, or a definition its query reads changed. The statement finds its table again by its name and refreshes it
 * holding the engine, as a statement sent after that change would.
 */
final class DynamicTableRefreshRestart extends RuntimeException {

    private static final long serialVersionUID = 1L;

    DynamicTableRefreshRestart(final String why) {
        super(why, null, false, false);
    }
}
