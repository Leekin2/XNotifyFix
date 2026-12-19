package android.os;

/**
 * Host-side test double for {@code android.os.Binder}.
 *
 * <p>The default calling UID is fail-closed: an unprivileged UID ({@link #DEFAULT_CALLING_UID},
 * Android's {@code nobody}) rather than root (0), so a test that forgets to set a caller can
 * never accidentally pass a privileged-UID guard. Tests choose the caller either with
 * {@link #setCallingUidForTest(Integer)} (takes precedence) or with
 * {@code -Dxnf.test.callingUid=<uid>}.
 */
public class Binder {
    /** Android {@code nobody} UID: never root/system/shell. */
    public static final int DEFAULT_CALLING_UID = 9999;

    private static volatile Integer sTestCallingUid;

    public static int getCallingUid() {
        Integer forced = sTestCallingUid;
        if (forced != null) {
            return forced.intValue();
        }
        return Integer.getInteger("xnf.test.callingUid", DEFAULT_CALLING_UID).intValue();
    }

    /** Overrides the calling UID for subsequent calls; {@code null} restores property/default lookup. */
    public static void setCallingUidForTest(Integer uid) {
        sTestCallingUid = uid;
    }

    public static long clearCallingIdentity() {
        return ((long) getCallingUid()) << 32;
    }

    public static void restoreCallingIdentity(long token) {
    }
}
