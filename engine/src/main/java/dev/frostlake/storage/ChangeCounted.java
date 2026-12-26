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
package dev.frostlake.storage;

/**
 * Something a statement reads that counts the changes made to it, so that a statement which read it without holding
 * the engine's data can tell whether it stands as it was read (see {@link StatementReadSet}). The count moves with
 * every change, in the same step as the change as a reader sees it.
 */
public interface ChangeCounted {

    /**
     * How many changes have been made so far.
     *
     * @return the count
     */
    long changeCount();
}
