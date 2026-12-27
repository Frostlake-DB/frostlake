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
package dev.frostlake.replication;

import java.io.ObjectInputFilter;

/**
 * What an account and the server of another one say to each other: the paths a request is sent to, the names of what
 * it asks in its JSON body, and the classes a copy that came over a network may hold.
 *
 * <p>Every request names the account it is meant for and the account that sends it, by organization, name and
 * locator. A check is answered 200 with an empty JSON object; a copy 200 with the stream
 * {@link dev.frostlake.persistence.DatabaseCopy#writeTo} writes, without the rows the asking account named as held, or
 * 204 where the database stands as the asking account holds it. A refusal is answered {@link #REFUSED} with its
 * sentence under {@link #MESSAGE}.
 */
public final class ReplicationProtocol {

    /** What every path of replication begins with. */
    public static final String CONTEXT = "/api/replication/";
    /** Asks whether a database is a primary the asking account may replicate. */
    public static final String CHECK = CONTEXT + "check";
    /** Asks for a copy of a primary. */
    public static final String COPY = CONTEXT + "copy";
    /** The account a request is meant for, as {@link AccountName#spelled} spells it. */
    public static final String ACCOUNT = "account";
    /** The primary's stored name. */
    public static final String DATABASE = "database";
    /** The asking account's organization. */
    public static final String ASKING_ORGANIZATION = "askingOrganization";
    /** The asking account's name. */
    public static final String ASKING_ACCOUNT = "askingAccount";
    /** The asking account's locator. */
    public static final String ASKING_LOCATOR = "askingLocator";
    /** The run of the asked account's engine the asking account's content was copied from, where it holds any. */
    public static final String HELD_RUN = "heldRun";
    /** The state that content was copied from. */
    public static final String HELD_STATE = "heldState";
    /** The write marks of the tables whose rows the asking account holds, which are not sent again. */
    public static final String HELD_MARKS = "heldMarks";
    /** The header of an answer that names the state the copy is of, for the next request to hand back. */
    public static final String STATE_HEADER = "Frostlake-Copy-State";
    /** Where an answer that refuses holds its sentence. */
    public static final String MESSAGE = "errorMessage";
    /** The status of a refusal. */
    public static final int REFUSED = 422;
    /** The media type of a copy. */
    public static final String COPY_TYPE = "application/x-frostlake-database-copy";

    /**
     * The classes a copy holds: the engine's own, and the plain values and collections of the JDK. Any other class
     * in an answer refuses it before an object of it is made.
     */
    private static final ObjectInputFilter CLASSES = ObjectInputFilter.Config.createFilter(
        "dev.frostlake.**;java.lang.*;java.math.*;java.time.*;java.util.*;java.util.concurrent.*;"
            + "java.util.concurrent.atomic.*;!*");

    private ReplicationProtocol() {
    }

    /** @return what refuses every class a copy does not hold */
    public static ObjectInputFilter classes() {
        return CLASSES;
    }
}
