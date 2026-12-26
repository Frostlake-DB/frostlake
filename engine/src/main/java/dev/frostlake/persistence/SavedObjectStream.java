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

import dev.frostlake.types.NumericType;

import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectStreamClass;

/**
 * Reads the objects an engine saved: a snapshot, a checkpoint, the values of the log, a copy of a database.
 *
 * <p>A saved class is known by its name and its serial number, and one whose number changed is refused. Every class an
 * engine saves has its number written down; {@link NumericType} had not while some engines saved it, and what those
 * wrote is read here by the numbers it had then. Its fields were the same under each. No other number is taken for
 * another.
 */
public final class SavedObjectStream extends ObjectInputStream {

    /** The number of {@link NumericType} in what 0.5.0 saved. */
    private static final long NUMERIC_TYPE_OF_0_5 = 8784992767125356758L;
    /** Its number in what builds between 0.7.0 and the release after it saved. */
    private static final long NUMERIC_TYPE_AFTER_0_7 = 5833316455573016141L;

    /**
     * @param in what an engine saved
     * @throws IOException when it does not begin as saved objects do
     */
    public SavedObjectStream(final InputStream in) throws IOException {
        super(in);
    }

    @Override
    protected ObjectStreamClass readClassDescriptor() throws IOException, ClassNotFoundException {
        final ObjectStreamClass saved = super.readClassDescriptor();
        final long number = saved.getSerialVersionUID();
        if (NumericType.class.getName().equals(saved.getName())
                && (number == NUMERIC_TYPE_OF_0_5 || number == NUMERIC_TYPE_AFTER_0_7)) {
            return ObjectStreamClass.lookup(NumericType.class);
        }
        return saved;
    }
}
