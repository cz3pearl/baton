package me.mzj.baton.lang.run;

/**
 * {@link RunRuntimeService#startSkeletonWithRawDocs} 的单份原始素材输入记录
 *（{@code sourceLabel} 省略或传入 {@code null} 时默认为 {@code "原始数据"}）。
 */
public record RawDocInput(String sourceLabel, String content) {

    public static final String DEFAULT_SOURCE_LABEL = "原始数据";

    public RawDocInput {
        if (sourceLabel == null) {
            sourceLabel = DEFAULT_SOURCE_LABEL;
        }
    }

    public RawDocInput(String content) {
        this(DEFAULT_SOURCE_LABEL, content);
    }

    public static RawDocInput of(String content) {
        return new RawDocInput(DEFAULT_SOURCE_LABEL, content);
    }

    public static RawDocInput of(String sourceLabel, String content) {
        return new RawDocInput(sourceLabel, content);
    }
}
