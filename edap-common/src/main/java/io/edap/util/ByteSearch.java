package io.edap.util;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;

/**
 * Looks for one run of bytes inside another.
 *
 * The search is done in two steps, because doing it in one step is slow:
 * `memchr` finds the places where the first byte of the needle could be,
 * and a comparison says whether the rest of the needle is there too.
 *
 * Only the JDK 8 API is used, so the same source compiles on a JDK 8 server
 * and on the phone. Two things the newer JDKs have are used when they are
 * there, and worked around when they are not:
 *
 * - `Arrays.mismatch` arrived in JDK 9 and is vectorised by the JIT. On
 *   JDK 8 the comparison is a plain loop.
 * - `sun.misc.Unsafe` can read eight bytes at a time. It is reached by
 *   reflection, and it is only used when a probe has proved that it reads
 *   what this code thinks it reads; otherwise the bytes are assembled by
 *   hand.
 */
public final class ByteSearch {

    private ByteSearch() {
    }

    // MARK: - The byte tricks

    /** One in every byte, for spreading a value over eight bytes. */
    private static final long ONES = 0x0101010101010101L;

    /** The high bit of every byte, which is where a zero byte shows up. */
    private static final long HIGH = 0x8080808080808080L;

    /**
     * Reads eight bytes as one little-endian number.
     *
     * The order is set here rather than taken from the machine, so that the
     * place of the byte that was found does not depend on the hardware.
     */
    private static long readLittle(byte[] a, int at) {
        return (a[at] & 0xFFL)
                | ((a[at + 1] & 0xFFL) << 8)
                | ((a[at + 2] & 0xFFL) << 16)
                | ((a[at + 3] & 0xFFL) << 24)
                | ((a[at + 4] & 0xFFL) << 32)
                | ((a[at + 5] & 0xFFL) << 40)
                | ((a[at + 6] & 0xFFL) << 48)
                | ((a[at + 7] & 0xFFL) << 56);
    }

    /**
     * Finds the zero byte in a number.
     *
     * The trick: subtracting one from every byte turns a zero into 0xFF
     * with a borrow, and the borrow is caught by the high bit of the byte
     * next to it. The bytes that were zero are the ones whose high bit is
     * set in the result, and the lowest of them is the first one.
     */
    private static int firstZeroByte(long value) {
        long zeros = (value - ONES) & ~value & HIGH;
        if (zeros == 0) {
            return -1;
        }
        return Long.numberOfTrailingZeros(zeros) >>> 3;
    }

    // MARK: - The eight bytes at a time

    /** Reads eight bytes of a byte array with one machine word. */
    private static final MethodHandle UNSAFE_GET_LONG;

    /** What has to be added to the index to get to the bytes. */
    private static final long UNSAFE_OFFSET;

    /** Whether the eight-byte read has been proved to work. */
    private static final boolean USE_UNSAFE;

    static {
        MethodHandle getLong = null;
        long offset = 0L;
        boolean usable = false;
        try {
            Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
            Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
            theUnsafe.setAccessible(true);
            Object unsafe = theUnsafe.get(null);

            Method baseOffset = unsafeClass.getMethod("arrayBaseOffset", Class.class);
            long base = ((Number) baseOffset.invoke(unsafe, byte[].class)).longValue();
            Method getLongMethod = unsafeClass.getMethod("getLong", Object.class, long.class);
            // The read is a method on the unsafe object, so the object is
            // bound to the handle and the handle takes the array and the
            // offset from then on.
            MethodHandle handle = MethodHandles.publicLookup()
                    .unreflect(getLongMethod)
                    .bindTo(unsafe);

            // The probe: eight bytes that are 0, 1, 2, 3, 4, 5, 6, 7 read as
            // one little-endian number. The JVM wants the offset of the
            // array's first byte; some runtimes want the index itself. Both
            // are tried, and only the one that reads the right bytes is
            // kept.
            byte[] probe = new byte[16];
            for (int i = 0; i < 16; i++) {
                probe[i] = (byte) i;
            }
            long expected = 0x0706050403020100L;
            long[] candidates = {base, 0L};
            for (long candidate : candidates) {
                try {
                    long read = (long) handle.invokeExact((Object) probe, candidate);
                    if (read == expected) {
                        getLong = handle;
                        offset = candidate;
                        usable = true;
                        break;
                    }
                } catch (Throwable ignored) {
                    // This way of reading does not work here.
                }
            }
        } catch (Throwable ignored) {
            // No unsafe read on this machine; the bytes are assembled by hand.
        }
        UNSAFE_GET_LONG = getLong;
        UNSAFE_OFFSET = offset;
        USE_UNSAFE = usable;
    }

    /**
     * Finds the first byte equal to the target.
     *
     * The range is `[from, to)`. The answer is -1 when there is no such byte
     * in the range.
     */
    public static int memchr(byte[] a, byte target, int from, int to) {
        checkRange(a.length, from, to);
        int i = from;

        // The head, up to the next group of eight, is looked at one byte at
        // a time: the groups start on a multiple of eight, so that the byte
        // that is found is the first one in its group.
        while (i < to && (i & 7) != 0) {
            if (a[i] == target) {
                return i;
            }
            i++;
        }

        long wanted = ONES * (target & 0xFF);
        if (USE_UNSAFE) {
            while (i + 8 <= to) {
                long read;
                try {
                    read = (long) UNSAFE_GET_LONG.invokeExact((Object) a, UNSAFE_OFFSET + i);
                } catch (Throwable t) {
                    // The read stopped working; carry on by hand.
                    break;
                }
                int at = firstZeroByte(read ^ wanted);
                if (at >= 0) {
                    return i + at;
                }
                i += 8;
            }
        }
        while (i + 8 <= to) {
            int at = firstZeroByte(readLittle(a, i) ^ wanted);
            if (at >= 0) {
                return i + at;
            }
            i += 8;
        }

        // The tail.
        while (i < to) {
            if (a[i] == target) {
                return i;
            }
            i++;
        }
        return -1;
    }

    // MARK: - The comparison

    /** `Arrays.mismatch`, which arrived in JDK 9. */
    private static final MethodHandle ARRAY_MISMATCH;

    static {
        MethodHandle mismatch = null;
        try {
            mismatch = MethodHandles.publicLookup().findStatic(
                    Arrays.class,
                    "mismatch",
                    MethodType.methodType(
                            int.class, byte[].class, int.class, int.class, byte[].class, int.class));
        } catch (Throwable ignored) {
            // JDK 8: there is no such method, and the loop below is used.
        }
        ARRAY_MISMATCH = mismatch;
    }

    /**
     * Compares two runs of bytes.
     *
     * The answer is the place where the two runs first differ, or -1 when
     * they are the same. The runs have to be the same length.
     */
    public static int mismatch(byte[] a, int aFrom, int aTo, byte[] b, int bFrom, int bTo) {
        checkRange(a.length, aFrom, aTo);
        checkRange(b.length, bFrom, bTo);
        if (ARRAY_MISMATCH != null) {
            try {
                return (int) ARRAY_MISMATCH.invokeExact(
                        (byte[]) a, aFrom, aTo, (byte[]) b, bFrom, bTo);
            } catch (RuntimeException | Error e) {
                throw e;
            } catch (Throwable ignored) {
                // Fall through to the loop.
            }
        }
        int length = aTo - aFrom;
        if (length != bTo - bFrom) {
            throw new IllegalArgumentException(
                    "Array lengths differ: " + length + " != " + (bTo - bFrom));
        }
        for (int i = 0; i < length; i++) {
            if (a[aFrom + i] != b[bFrom + i]) {
                return i;
            }
        }
        return -1;
    }

    // MARK: - The search

    /**
     * Looks for the needle in the haystack.
     *
     * The answer is where the needle first is, or -1 when it is not there at
     * all. An empty needle is at the start, as with `String.indexOf`.
     */
    public static int indexOf(byte[] haystack, byte[] needle) {
        return indexOf(haystack, needle, 0);
    }

    /** Looks for the needle in the haystack, starting at a place in it. */
    public static int indexOf(byte[] haystack, byte[] needle, int fromIndex) {
        if (fromIndex < 0) {
            throw new IndexOutOfBoundsException("fromIndex < 0: " + fromIndex);
        }
        if (needle.length == 0) {
            // An empty needle is at the end of the haystack, as with String.
            return Math.min(fromIndex, haystack.length);
        }
        if (fromIndex >= haystack.length) {
            return -1;
        }
        int length = needle.length;
        int last = haystack.length - length;
        if (last < fromIndex) {
            return -1;
        }
        if (length == 1) {
            return memchr(haystack, needle[0], fromIndex, haystack.length);
        }

        int at = fromIndex;
        while (at <= last) {
            int candidate = memchr(haystack, needle[0], at, last + 1);
            if (candidate < 0) {
                return -1;
            }
            if (mismatch(haystack, candidate, candidate + length, needle, 0, length) < 0) {
                return candidate;
            }
            at = candidate + 1;
        }
        return -1;
    }

    /** Whether the needle is in the haystack at all. */
    public static boolean contains(byte[] haystack, byte[] needle) {
        return indexOf(haystack, needle) >= 0;
    }

    // MARK: - The helpers

    /** Checks that a range is inside an array of that length. */
    private static void checkRange(int length, int from, int to) {
        if (from < 0 || to > length || from > to) {
            throw new IndexOutOfBoundsException(
                    "Range [" + from + ", " + to + ") out of bounds for length " + length);
        }
    }

    /** Whether the eight-byte read is in use. The tests want to know. */
    static boolean usingUnsafeRead() {
        return USE_UNSAFE;
    }
}
