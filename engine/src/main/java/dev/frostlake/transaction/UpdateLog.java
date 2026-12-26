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

package dev.frostlake.transaction;

import dev.frostlake.storage.Row;

public class UpdateLog extends TransactionLog {
        private final int rowIndex;
        private final long rowId;
        private final Row oldRow;
        private final Row newRow;

        public UpdateLog(final String tableName, final int rowIndex, final long rowId,
                                 final Row oldRow, final Row newRow) {
            super(tableName);
            this.rowIndex = rowIndex;
            this.rowId = rowId;
            this.oldRow = oldRow;
            this.newRow = newRow;
        }

        /** Where the row stood when the change was made: rows other sessions wrote or deleted since may have moved it. */
        public int getRowIndex() {
            return rowIndex;
        }

        /** The row's identity, which it keeps wherever it stands. */
        public long getRowId() {
            return rowId;
        }

        public Row getOldRow() {
            return oldRow;
        }

        public Row getNewRow() {
            return newRow;
        }
    }
