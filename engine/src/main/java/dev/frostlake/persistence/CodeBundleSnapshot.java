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

/** A code bundle as a snapshot keeps it: where its one version was copied from, its owner and its comment. */
public class CodeBundleSnapshot implements Serializable {
    private static final long serialVersionUID = 1L;

    /** The canonical name. */
    public String name;

    /** The stage location its version was copied from. */
    public String sourceLocation;

    /** The database of the stage that holds the files. */
    public String stageDatabase;

    /** The canonical name of the stage that holds the files. */
    public String stageName;

    /** The owning role. */
    public String owner;

    /** The comment, or null. */
    public String comment;

    /** When it was created. */
    public Instant createdOn;

    /** When it was last changed. */
    public Instant updatedOn;
}
