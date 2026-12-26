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
 * A VALUES item refused for reading a name found outside the clause (see ValuesOuterNames). The clause is compiled
 * with the FROM item that holds it, so a subquery holding it is refused at once, as a name it cannot resolve is,
 * ahead of any judgement of the query around it.
 */
public class ValuesOuterReadRefusal extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * @param refusal the item's refusal, {@code Invalid expression [...] in VALUES clause}
     */
    public ValuesOuterReadRefusal(final RuntimeException refusal) {
        super(refusal.getMessage());
    }
}
