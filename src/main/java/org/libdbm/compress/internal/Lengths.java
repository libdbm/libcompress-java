package org.libdbm.compress.internal;

import java.util.Arrays;

/**
 * Length-limited Huffman code lengths. The tree is built with a binary-heap priority queue, and while any code is
 * longer than the limit the frequencies are halved, rounding up, and the tree rebuilt.
 */
public final class Lengths {

    private int[] scaled = new int[0];
    private long[] weight = new long[0];
    private int[] left = new int[0];
    private int[] right = new int[0];
    private int[] symbol = new int[0];
    private int[] heap = new int[0];

    /** A builder whose scratch arrays grow to the largest alphabet seen and are reused. */
    public Lengths() {
    }

    /**
     * Code lengths for {@code frequencies}, none longer than {@code most} bits, in a new array.
     *
     * @param frequencies the symbol frequencies
     * @param most the longest code allowed
     * @return the code length of each symbol, 0 for an unused one
     */
    public static int[] limited(final int[] frequencies, final int most) {
        return new Lengths().limited(frequencies, frequencies.length, most, new int[frequencies.length]);
    }

    /**
     * Code lengths for {@code frequencies[0, size)}, none longer than {@code most} bits, written to
     * {@code lengths[0, size)}.
     *
     * @param frequencies the symbol frequencies
     * @param size the number of symbols
     * @param most the longest code allowed
     * @param lengths where the code lengths go, 0 for an unused symbol
     * @return {@code lengths}
     */
    public int[] limited(final int[] frequencies, final int size, final int most, final int[] lengths) {
        var used = 0;
        for (var i = 0; i < size; i++) {
            if (frequencies[i] > 0) {
                used++;
            }
        }
        if (used > 0 && most < 1) {
            throw new IllegalArgumentException(used + " symbols cannot fit in " + most + "-bit codes");
        }
        if (most < 31 && used > 1 << most) {
            throw new IllegalArgumentException(used + " symbols cannot fit in " + most + "-bit codes");
        }
        reserve(size);
        System.arraycopy(frequencies, 0, scaled, 0, size);
        while (true) {
            build(size, lengths);
            var fits = true;
            for (var i = 0; i < size; i++) {
                if (lengths[i] > most) {
                    fits = false;
                    break;
                }
            }
            if (fits) {
                return lengths;
            }
            for (var i = 0; i < size; i++) {
                scaled[i] = scaled[i] > 0 ? (scaled[i] >>> 1) + (scaled[i] & 1) : 0;
            }
        }
    }

    private void reserve(final int size) {
        if (scaled.length < size) {
            scaled = new int[size];
            weight = new long[2 * size];
            left = new int[2 * size];
            right = new int[2 * size];
            symbol = new int[2 * size];
            heap = new int[2 * size];
        }
    }

    private void build(final int size, final int[] lengths) {
        Arrays.fill(lengths, 0, size, 0);
        // Nodes: leaves first, then parents; a node's children are left and right, or -1 for a leaf.
        var nodes = 0;
        var count = 0;
        for (var i = 0; i < size; i++) {
            if (scaled[i] > 0) {
                weight[nodes] = scaled[i];
                left[nodes] = -1;
                right[nodes] = -1;
                symbol[nodes] = i;
                count = add(heap, count, weight, nodes++);
            }
        }
        if (count == 0) {
            return;
        }
        while (count > 1) {
            final var first = heap[0];
            count = remove(heap, count, weight);
            final var second = heap[0];
            count = remove(heap, count, weight);
            weight[nodes] = weight[first] + weight[second];
            left[nodes] = first;
            right[nodes] = second;
            symbol[nodes] = -1;
            count = add(heap, count, weight, nodes++);
        }
        final var root = heap[0];
        if (left[root] < 0) {
            // A single used symbol still needs a 1-bit code.
            lengths[symbol[root]] = 1;
            return;
        }
        depths(root, 0, left, right, symbol, lengths);
    }

    private static void depths(final int node, final int depth, final int[] left, final int[] right,
            final int[] symbol, final int[] lengths) {
        if (left[node] < 0) {
            lengths[symbol[node]] = depth;
            return;
        }
        depths(left[node], depth + 1, left, right, symbol, lengths);
        depths(right[node], depth + 1, left, right, symbol, lengths);
    }

    /** Adds {@code node} to the heap: append, then bubble up while strictly smaller than the parent. */
    private static int add(final int[] heap, final int count, final long[] weight, final int node) {
        var index = count;
        heap[index] = node;
        while (index > 0) {
            final var parent = (index - 1) / 2;
            if (weight[heap[index]] >= weight[heap[parent]]) {
                break;
            }
            swap(heap, index, parent);
            index = parent;
        }
        return count + 1;
    }

    /** Removes the heap's root: move the last node to the root, then bubble down. */
    private static int remove(final int[] heap, final int count, final long[] weight) {
        final var size = count - 1;
        if (size > 0) {
            heap[0] = heap[size];
            var index = 0;
            while (true) {
                final var first = 2 * index + 1;
                final var second = 2 * index + 2;
                var smallest = index;
                if (first < size && weight[heap[first]] < weight[heap[smallest]]) {
                    smallest = first;
                }
                if (second < size && weight[heap[second]] < weight[heap[smallest]]) {
                    smallest = second;
                }
                if (smallest == index) {
                    break;
                }
                swap(heap, index, smallest);
                index = smallest;
            }
        }
        return size;
    }

    private static void swap(final int[] heap, final int a, final int b) {
        final var value = heap[a];
        heap[a] = heap[b];
        heap[b] = value;
    }
}
