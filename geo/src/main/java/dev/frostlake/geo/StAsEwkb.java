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

package dev.frostlake.geo;

import dev.frostlake.executor.GeoOutput;
import dev.frostlake.functions.BuiltInFunction;
import dev.frostlake.types.BinaryType;
import dev.frostlake.values.BinaryValue;
import dev.frostlake.values.GeoValue;

import java.util.List;

/**
 * ST_ASEWKB — the value's little-endian EWKB bytes: the WKB with the SRID flag raised in its outermost type word and
 * the SRID behind it, a GEOMETRY of SRID 0 included ({@code 0101000020E6100000…}, live-verified). A MultiPoint of no
 * points is refused as ST_ASWKB refuses it.
 */
public class StAsEwkb extends BuiltInFunction {
    public StAsEwkb() { super("ST_ASEWKB", BinaryType.BINARY); }

    @Override
    public Object evaluate(final List<Object> args) {
        final GeoValue geo = GeoShapes.asGeo(args.get(0));
        if (geo == null) {
            return null;
        }
        GeoShapes.requireWkbWritable(geo.node());
        return BinaryValue.of(GeoOutput.extended(GeoShapes.toWkb(geo.node()), geo.getSrid()));
    }

    @Override
    public int getMinArgCount() { return 1; }
    @Override
    public int getMaxArgCount() { return 1; }

    @Override
    public boolean takesGeoOnly() { return true; }

    @Override
    public boolean refusesMissingArgumentsByType() { return true; }
}
