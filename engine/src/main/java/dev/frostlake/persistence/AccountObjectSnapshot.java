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
import java.util.HashMap;

/**
 * A resource monitor, a share, a failover or replication group or a connection as a snapshot keeps it: what every
 * object carries, and the kind's own settings by name. A value is a text, a number, a flag, an instant, a list of
 * texts or whole numbers, or what a share holds, kept as a role's grants are.
 */
public class AccountObjectSnapshot implements Serializable {

    private static final long serialVersionUID = 1L;

    /** The object's kind: RESOURCE_MONITOR, SHARE, FAILOVER_GROUP or CONNECTION. */
    public String kind;
    public String name;
    public String owner;
    public String comment;
    public Instant createdOn;
    public HashMap<String, String> tags = new HashMap<>();
    /** The kind's own settings by name; a setting that is not set is absent. */
    public HashMap<String, Serializable> settings = new HashMap<>();
}
