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

package dev.frostlake.task;

import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Task;

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * The root of the graph each task of one schema runs in, worked out once for as many tasks as are asked about: a
 * listing of every task's runs asks for each task's root, and each search for one walks the schema's tasks.
 */
public final class TaskRoots {

    private final Schema schema;
    private Map<Task, Task> roots;

    /**
     * @param schema the schema whose tasks are asked about
     */
    public TaskRoots(final Schema schema) {
        this.schema = schema;
    }

    /**
     * The root of the graph a task runs in.
     *
     * @param task a task of the schema
     * @return the task itself when nothing precedes it, the first root it hangs from, or null when none is found
     */
    public Task of(final Task task) {
        if (TaskGraphs.isRoot(task)) {
            return task;
        }
        if (roots == null) {
            roots = new IdentityHashMap<>();
            for (final Task candidate : schema.getTasks()) {
                if (TaskGraphs.isRoot(candidate)) {
                    for (final Task below : TaskGraphs.descendants(schema, candidate, true)) {
                        if (!roots.containsKey(below)) {
                            roots.put(below, candidate);
                        }
                    }
                }
            }
        }
        return roots.get(task);
    }
}
