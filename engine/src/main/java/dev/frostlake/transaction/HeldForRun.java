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

package dev.frostlake.transaction;

import dev.frostlake.storage.RowsLocked;

import java.util.Set;

/**
 * The holds of a task's run or an alert's evaluation: its thread holds the engine alone from before the run to after
 * it, so no statement of it takes anything or lets anything go (see {@link ScriptedRequest#beginRun}). A wait for a
 * lock gives up what the thread holds, not what is here (see {@link TableLockGate}).
 */
final class HeldForRun implements ScriptedLocks {

    @Override
    public void read() {
        // Held already.
    }

    @Override
    public void rest() {
        // Held already.
    }

    @Override
    public void readsRows() {
        // Held already.
    }

    @Override
    public void compute() {
        // Held already.
    }

    @Override
    public void apply() {
        // Held already.
    }

    @Override
    public void applyOver(final RowsToHold rows, final Set<RowsLocked> read) {
        // Held already.
    }

    @Override
    public void holdDataShared() {
        // Held already.
    }

    @Override
    public void releaseDataShared() {
        // Held already.
    }

    @Override
    public void publish() {
        // Held already.
    }

    @Override
    public boolean park() {
        return false;
    }

    @Override
    public void unpark() {
        // Held already.
    }

    @Override
    public void aloneInDatabase(final String database) {
        // Held already.
    }

    @Override
    public void aloneInDatabaseSharingData(final String database) {
        // Held already.
    }

    @Override
    public boolean sharesDataInDatabase() {
        return false;
    }

    @Override
    public boolean takeRefusal() {
        return false;
    }

    @Override
    public void keepRefusal() {
        // Held already.
    }

    @Override
    public void publishInDatabase(final String database) {
        // Held already.
    }

    @Override
    public void alone() {
        // Held already.
    }

    @Override
    public void aloneOverRows() {
        // Held already.
    }

    @Override
    public void catalogChanged() {
        // Held already.
    }

    @Override
    public boolean holdsDataAlone() {
        return true;
    }

    @Override
    public boolean isAlone() {
        return true;
    }

    @Override
    public void yieldToWaiting() {
        // Held already.
    }

    @Override
    public void release() {
        // Held already.
    }
}
