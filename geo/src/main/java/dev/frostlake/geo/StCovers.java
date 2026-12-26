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

import dev.frostlake.functions.BuiltInFunction;
import dev.frostlake.types.BooleanType;
import dev.frostlake.values.GeoValue;

import java.util.List;

/** ST_COVERS — whether no point of the second value lies outside the first, boundary included. */
public class StCovers extends BuiltInFunction {
    public StCovers() { super("ST_COVERS", BooleanType.BOOLEAN); }

    @Override
    public Object evaluate(final List<Object> args) {
        final GeoValue a = GeoShapes.asGeo(args.get(0));
        final GeoValue b = GeoShapes.asGeo(args.get(1));
        if (a == null || b == null) return null;
        GeoShapes.requireSameKind("ST_COVERS", a, b);
        GeoShapes.requireSameSrid(a, b);
        GeoRelation.requireNoCollectionForCovers(a, b);
        return Boolean.valueOf(GeoRelation.covers(a, b));
    }

    @Override
    public int getMinArgCount() { return 2; }
    @Override
    public int getMaxArgCount() { return 2; }

    @Override
    public boolean relatesGeoValues() { return true; }

    @Override
    public boolean refusesMissingArgumentsByType() { return true; }
}
