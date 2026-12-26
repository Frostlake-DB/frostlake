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

package dev.frostlake;

/**
 * What one thread keeps in an {@link EngineThreadLocal}; only that thread reads and writes it.
 *
 * @param <T> the value's type
 */
final class EngineThreadValue<T> {

    /** The value kept, null where {@link #held} is false. */
    T value;

    /** Whether the thread keeps a value, which may be null. */
    boolean held;
}
