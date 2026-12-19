package android.os;

/**
 * Host-side test double for {@code android.os.SystemClock}.
 *
 * <p>Android guarantees {@code elapsedRealtime() >= 0} and monotonic growth since boot.
 * {@code System.nanoTime()} has an arbitrary origin and may be negative or zero, so the
 * stub measures elapsed time from a class-load baseline and adds a positive boot offset.
 * Tests can pin the clock with {@code -Dxnf.test.elapsedRealtime=<ms>} (values {@code < 0}
 * are ignored and fall back to the monotonic clock).
 */
public final class SystemClock {
    /** Simulated time already elapsed since boot when the stub is first loaded. */
    public static final long START_OFFSET_MS = 60_000L;
    private static final long BASE_NANOS = System.nanoTime();

    private SystemClock() {}

    public static long elapsedRealtime() {
        long override = Long.getLong("xnf.test.elapsedRealtime", -1L).longValue();
        if (override >= 0L) {
            return override;
        }
        long sinceLoadMs = (System.nanoTime() - BASE_NANOS) / 1_000_000L;
        return START_OFFSET_MS + Math.max(0L, sinceLoadMs);
    }

    public static long elapsedRealtimeNanos() {
        return elapsedRealtime() * 1_000_000L;
    }

    public static long uptimeMillis() {
        return elapsedRealtime();
    }
}
