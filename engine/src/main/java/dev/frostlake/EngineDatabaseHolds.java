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

import dev.frostlake.metastore.DatabaseReader;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * What one request holds of the engine's databases, each of which has a lock of its own beside the engine's (see
 * {@link EngineAccess}). The request shares a database from the moment it first reads it in the catalog; a
 * statement that changes one database's objects and names no other takes that database alone, sharing the engine,
 * so that only the requests that read that database wait for it. Such a statement holds the engine's data alone as
 * well, so a request shares a database only while it holds none of the data: between two statements, and in a
 * statement that reads or computes without the data. A request that holds the engine alone takes nothing.
 *
 * <p>One thread uses it, the request's own.
 */
final class EngineDatabaseHolds implements DatabaseReader {

    private final ReentrantReadWriteLock engineLock;
    private final EngineDataLock dataLock;
    private final ConcurrentHashMap<String, ReentrantReadWriteLock> locks;

    /** The databases the request shares, by folded name. */
    private final Map<String, ReentrantReadWriteLock> shared = new HashMap<String, ReentrantReadWriteLock>();

    /** The database the request holds alone, by folded name, or null. */
    private String alone;
    private ReentrantReadWriteLock aloneLock;

    EngineDatabaseHolds(final ReentrantReadWriteLock engineLock, final EngineDataLock dataLock,
                        final ConcurrentHashMap<String, ReentrantReadWriteLock> locks) {
        this.dataLock = dataLock;
        this.engineLock = engineLock;
        this.locks = locks;
    }

    /** A database's lock: one for each name, folded, so that two spellings of a name never have two. */
    private ReentrantReadWriteLock lockOf(final String key) {
        ReentrantReadWriteLock lock = locks.get(key);
        if (lock == null) {
            final ReentrantReadWriteLock made = new ReentrantReadWriteLock();
            lock = locks.putIfAbsent(key, made);
            if (lock == null) {
                lock = made;
            }
        }
        return lock;
    }

    private static String keyOf(final String database) {
        return database.toUpperCase(Locale.ROOT);
    }

    @Override
    public void reading(final String database) {
        if (engineLock.isWriteLockedByCurrentThread() || dataLock.shares()
                || dataLock.holdsAll()) {
            // It holds the engine alone, or the data, which a statement that changes a database holds alone too:
            // no database changes under it.
            return;
        }
        final String key = keyOf(database);
        if (key.equals(alone) || shared.containsKey(key)) {
            return;
        }
        final ReentrantReadWriteLock lock = lockOf(key);
        if (shared.isEmpty()) {
            // Its first: it waits its turn behind a statement that waits to take the database alone, so that the
            // requests that read a database one after another do not keep such a statement out for good.
            lock.readLock().lock();
        } else if (!lock.readLock().tryLock()) {
            // One more, while it shares another: taken past the statements that wait, where none holds the
            // database now. Two requests that each shared one database and waited behind such a statement for
            // the other's would wait for good; a statement that holds a database alone waits for no other.
            lock.readLock().lock();
        }
        shared.put(key, lock);
    }

    /**
     * Lets a statement that waits to take a database alone in, between two statements of the request: every
     * database the request shares that one waits for is let go, and shared again in its turn, behind those that
     * wait - or, for a request that holds the data, when it next reads the database.
     *
     * @param again whether the request waits its turn to share the databases again
     */
    void yieldToWaiting(final boolean again) {
        if (shared.isEmpty()) {
            return;
        }
        List<String> wanted = null;
        for (final Map.Entry<String, ReentrantReadWriteLock> held : shared.entrySet()) {
            if (held.getValue().hasQueuedThreads()) {
                if (wanted == null) {
                    wanted = new ArrayList<String>();
                }
                wanted.add(held.getKey());
            }
        }
        if (wanted == null) {
            return;
        }
        final List<ReentrantReadWriteLock> let = new ArrayList<ReentrantReadWriteLock>();
        for (final String key : wanted) {
            final ReentrantReadWriteLock lock = shared.remove(key);
            lock.readLock().unlock();
            let.add(lock);
        }
        if (again) {
            for (int i = 0; i < wanted.size(); i++) {
                let.get(i).readLock().lock();
                shared.put(wanted.get(i), let.get(i));
            }
        }
    }

    /** Lets go of every database the request shares. */
    void releaseShared() {
        for (final ReentrantReadWriteLock lock : shared.values()) {
            lock.readLock().unlock();
        }
        shared.clear();
    }

    /**
     * Takes a database alone, waiting for the requests that share it. The request shares no database meanwhile: one
     * that waited for a database while it held another could wait for a request that waits for it.
     *
     * @param database the database's name
     */
    void takeAlone(final String database) {
        releaseShared();
        final String key = keyOf(database);
        final ReentrantReadWriteLock lock = lockOf(key);
        lock.writeLock().lock();
        alone = key;
        aloneLock = lock;
    }

    /**
     * Takes a database alone where no request shares it or holds it now, without waiting.
     *
     * @param database the database's name
     * @return whether the request holds it alone now
     */
    boolean tryAlone(final String database) {
        releaseShared();
        final String key = keyOf(database);
        final ReentrantReadWriteLock lock = lockOf(key);
        if (!lock.writeLock().tryLock()) {
            return false;
        }
        alone = key;
        aloneLock = lock;
        return true;
    }

    /** Lets go of the database the request holds alone, if it holds one. */
    void releaseAlone() {
        if (aloneLock != null) {
            aloneLock.writeLock().unlock();
            aloneLock = null;
            alone = null;
        }
    }

    /**
     * The database the request holds alone.
     *
     * @return its folded name, or null
     */
    String alone() {
        return alone;
    }

    /** Lets go of everything, as the request ends. */
    void releaseAll() {
        releaseAlone();
        releaseShared();
    }
}
