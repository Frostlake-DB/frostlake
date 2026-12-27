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

import java.io.IOException;

/**
 * The rows a secondary database holds as a logged refresh of it is read again: the ones it held when the refresh
 * was applied first, which its file leaves out where the primary's table had not changed.
 */
public interface RowsInPlace {

    /**
     * The rows of one table as they stand.
     *
     * @param place the table
     * @return the rows, or null where the database holds no such table
     * @throws IOException when what the database holds is not what the refresh was applied over
     */
    CopiedTable rowsOf(TablePlace place) throws IOException;
}
