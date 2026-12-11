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

/**
 * Work for a transaction's end that touches only what every statement reads holding the engine's data, or looks at
 * again after it computed: a stream's records, a table's load history. A transaction that holds only such work
 * beside its rows is ended holding the data alone, the engine shared (see
 * {@link Transaction#endsOverRowsAndStreams}); any other outcome is ended by a request that holds the engine alone.
 */
public interface DataHeldOutcome extends TransactionOutcome {
}
