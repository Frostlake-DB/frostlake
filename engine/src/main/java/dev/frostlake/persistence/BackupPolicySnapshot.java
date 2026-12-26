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

import java.io.Serializable;
import java.time.Instant;
import java.util.Map;

/** A backup policy as a snapshot keeps it: its schedule, the days a backup is kept, its owner, comment and tags. */
public class BackupPolicySnapshot implements Serializable {
    private static final long serialVersionUID = 1L;

    /** The canonical name. */
    public String name;

    /** The schedule as written, or null. */
    public String schedule;

    /** The days a backup is kept, or null. */
    public Long expireAfterDays;

    /** The owning role. */
    public String owner;

    /** The comment, or null. */
    public String comment;

    /** When it was created. */
    public Instant createdOn;

    /** The tags set on it, or null when it carries none. */
    public Map<String, String> tags;
}
