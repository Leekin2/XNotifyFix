package android.os;

public final class SystemClock {
    public static long elapsedRealtime() {
        long override = Long.getLong("xnf.test.elapsedRealtime", -1L).longValue();
        return override >= 0L ? override : (System.nanoTime() / 1_000_000L);
    }
}
