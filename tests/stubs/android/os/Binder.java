package android.os;

public class Binder {
    public static int getCallingUid() {
        return Integer.getInteger("xnf.test.callingUid", 0).intValue();
    }
}
