package android.content;

/**
 * Host-side test double for {@code android.content.ComponentName}.
 * Mirrors the framework contract: a {@code null} package or class name throws
 * {@link NullPointerException} at construction time.
 */
public final class ComponentName {
    private final String pkg;
    private final String cls;

    public ComponentName(String pkg, String cls) {
        if (pkg == null) {
            throw new NullPointerException("package name is null");
        }
        if (cls == null) {
            throw new NullPointerException("class name is null");
        }
        this.pkg = pkg;
        this.cls = cls;
    }

    public String getPackageName() {
        return pkg;
    }

    public String getClassName() {
        return cls;
    }
}
