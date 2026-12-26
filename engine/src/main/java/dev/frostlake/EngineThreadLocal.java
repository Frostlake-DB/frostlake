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

import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * A thread-local of one engine whose values reach that engine. A plain one would keep the engine alive: each thread
 * that used it holds its value strongly, and a value reaching the engine reaches the thread-local itself, so neither
 * goes while the thread lives, shut down or not. Here the engine holds the values and the thread refers to its own
 * weakly, so an engine nobody uses any more is freed whichever threads ran its statements, and a value is freed with
 * its thread.
 *
 * <p>Reading and setting a value touch only the thread's own place; the lock is taken once a thread, as it first
 * keeps a value.
 *
 * @param <T> the value's type
 */
public class EngineThreadLocal<T> extends ThreadLocal<T> {

    /** Each thread's place, which keeps it while both the thread and this object live. */
    private final Map<Thread, EngineThreadValue<T>> places = new WeakHashMap<Thread, EngineThreadValue<T>>();

    private final ThreadLocal<WeakReference<EngineThreadValue<T>>> here =
        new ThreadLocal<WeakReference<EngineThreadValue<T>>>();

    @Override
    public T get() {
        final EngineThreadValue<T> place = place();
        if (place != null && place.held) {
            return place.value;
        }
        final T initial = initialValue();
        if (initial != null) {
            set(initial);
        }
        return initial;
    }

    @Override
    public void set(final T value) {
        EngineThreadValue<T> place = place();
        if (place == null) {
            place = new EngineThreadValue<T>();
            synchronized (places) {
                places.put(Thread.currentThread(), place);
            }
            here.set(new WeakReference<EngineThreadValue<T>>(place));
        }
        place.value = value;
        place.held = true;
    }

    @Override
    public void remove() {
        final EngineThreadValue<T> place = place();
        if (place != null) {
            place.value = null;
            place.held = false;
        }
    }

    /** The running thread's place, or null where it has kept no value yet. */
    private EngineThreadValue<T> place() {
        final WeakReference<EngineThreadValue<T>> known = here.get();
        return known == null ? null : known.get();
    }
}
