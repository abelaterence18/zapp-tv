package com.zapptv.data;

import java.util.Arrays;

/**
 * Where every row of an updated list goes, moving as few rows as possible.
 *
 * Rows are stored with an order value that has room between neighbours. When the provider adds a film near the top, the
 * films below it keep their values and only the new one gets a value in between – instead of all of them being saved
 * again because "they moved down one place".
 */
public final class ListOrder {
    private ListOrder() {}

    /** room between two neighbours */
    public static final int STEP = 1024;
    /** "this row is new" in the old values */
    public static final int NEW = Integer.MIN_VALUE;
    private static final long LIMIT = 2_000_000_000L;

    /** the order value of place i in a list that is saved from scratch */
    public static int spaced(int i, int n) {
        long step = Math.max(1, Math.min(STEP, LIMIT / Math.max(1, n)));
        return (int) (i * step);
    }

    /**
     * @param old the stored order value of each row, in the NEW list order (NEW = not stored yet)
     * @return the order value of each row: strictly increasing, and equal to the old one wherever possible
     */
    public static int[] plan(int[] old) {
        int n = old.length;
        int[] out = new int[n];
        boolean[] keep = keep(old);
        int i = 0;
        while (i < n) {
            if (keep[i]) { out[i] = old[i]; i++; continue; }
            int j = i;
            while (j < n && !keep[j]) j++;          // rows i..j-1 need a value between their two kept neighbours
            int m = j - i;
            boolean hasLo = i > 0, hasHi = j < n;
            long lo = hasLo ? out[i - 1] : 0, hi = hasHi ? old[j] : 0;
            for (int k = 0; k < m; k++) {
                long v;
                if (hasLo && hasHi) {
                    long gap = hi - lo;
                    if (gap - 1 < m) return respace(n);     // no room left here: the whole list gets fresh room, once
                    v = lo + gap * (k + 1) / (m + 1);
                } else if (hasLo) v = lo + (long) STEP * (k + 1);
                else if (hasHi) v = hi - (long) STEP * (m - k);
                else return respace(n);
                if (v > LIMIT || v < -LIMIT) return respace(n);
                out[i + k] = (int) v;
            }
            i = j;
        }
        return out;
    }

    private static int[] respace(int n) {
        int[] out = new int[n];
        for (int i = 0; i < n; i++) out[i] = spaced(i, n);
        return out;
    }

    /** the largest set of stored rows that are already in the right order (longest increasing run of old values) */
    private static boolean[] keep(int[] old) {
        int n = old.length;
        boolean[] keep = new boolean[n];
        int[] tail = new int[n];      // tail[l] = row that ends the best run of length l + 1
        int[] prev = new int[n];
        int len = 0;
        for (int i = 0; i < n; i++) {
            if (old[i] == NEW) continue;
            int a = 0, b = len;
            while (a < b) { int mid = (a + b) >>> 1; if (old[tail[mid]] < old[i]) a = mid + 1; else b = mid; }
            prev[i] = a > 0 ? tail[a - 1] : -1;
            tail[a] = i;
            if (a == len) len++;
        }
        for (int i = len > 0 ? tail[len - 1] : -1; i >= 0; i = prev[i]) keep[i] = true;
        return keep;
    }
}
