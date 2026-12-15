package android.os;

import java.io.File;

public abstract class FileObserver {
    public static final int MODIFY = 0x00000002;
    public static final int ATTRIB = 0x00000004;
    public static final int CLOSE_WRITE = 0x00000008;
    public static final int DELETE_SELF = 0x00000400;
    public static final int MOVE_SELF = 0x00000800;

    public FileObserver(File file, int mask) {}
    public FileObserver(String path, int mask) {}

    public void startWatching() {}
    public void stopWatching() {}
    public abstract void onEvent(int event, String path);
}
