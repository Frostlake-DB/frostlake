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

/**
 * The boxes a sequence of edges lie in, held as a tree over the sequence: the edges whose box meets another box are
 * found in their own order without looking at every edge. Edges that follow each other lie close to each other, so the
 * box around a run of them leaves most of a ring out at once.
 */
final class EdgeBoxes {

    private final int axes;
    private final int leaves;
    /** Per node its box, least values and then greatest; the children of node n are 2n and 2n + 1. */
    private final double[] boxes;

    /**
     * @param edges the edges' boxes, the least value on each axis and then the greatest
     * @param axes  how many axes a box has
     */
    EdgeBoxes(final double[][] edges, final int axes) {
        this.axes = axes;
        int width = 1;
        while (width < edges.length) {
            width *= 2;
        }
        leaves = width;
        boxes = new double[2 * width * 2 * axes];
        for (int node = 2 * width - 1; node >= 1; node--) {
            final int at = node * 2 * axes;
            for (int axis = 0; axis < axes; axis++) {
                if (node >= width) {
                    final boolean held = node - width < edges.length;
                    boxes[at + axis] = held ? edges[node - width][axis] : Double.POSITIVE_INFINITY;
                    boxes[at + axes + axis] = held ? edges[node - width][axes + axis] : Double.NEGATIVE_INFINITY;
                } else {
                    final int left = 2 * at;
                    final int right = left + 2 * axes;
                    boxes[at + axis] = Math.min(boxes[left + axis], boxes[right + axis]);
                    boxes[at + axes + axis] = Math.max(boxes[left + axes + axis], boxes[right + axes + axis]);
                }
            }
        }
    }

    /**
     * The first edge from a place on whose box meets the given one, touching included.
     *
     * @param box  the box, the least value on each axis and then the greatest
     * @param from the place in the sequence to look from
     * @return the edge's place, or -1 where there is none
     */
    int next(final double[] box, final int from) {
        if (from >= leaves) {
            return -1;
        }
        int node = leaves + from;
        while (true) {
            if (meets(node, box)) {
                if (node >= leaves) {
                    return node - leaves;
                }
                node = 2 * node;
                continue;
            }
            // On to the subtree right of this one: up past every right child, then over to the sibling.
            while ((node & 1) == 1) {
                node >>= 1;
            }
            if (node == 0) {
                return -1;
            }
            node++;
        }
    }

    private boolean meets(final int node, final double[] box) {
        final int at = node * 2 * axes;
        for (int axis = 0; axis < axes; axis++) {
            if (boxes[at + axis] > box[axes + axis] || box[axis] > boxes[at + axes + axis]) {
                return false;
            }
        }
        return true;
    }
}
