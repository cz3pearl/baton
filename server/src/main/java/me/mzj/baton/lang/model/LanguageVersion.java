package me.mzj.baton.lang.model;

/**
 * 规范语言版本“主版本.次版本”（当前语言版本唯一定义处）。
 */
public record LanguageVersion(int major, int minor) {

    public static final LanguageVersion CURRENT = new LanguageVersion(9, 15);

    public LanguageVersion {
        if (major < 0 || minor < 0) {
            throw new IllegalArgumentException("语言版本号不能为负数: " + major + "." + minor);
        }
    }

    /**
     * 读入时接受主版本与当前相同、且次版本不高于当前版本的包。
     */
    public boolean isSupportedByCurrent() {
        return this.major == CURRENT.major && this.minor <= CURRENT.minor;
    }

    public String format() {
        return major + "." + minor;
    }
}
