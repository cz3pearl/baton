package me.mzj.baton.typelibrary;

/**
 * 类型库接口层专用错误码（计划 2.9a 防覆盖原则，见 docs/design/type-library-api.md 第二节）：
 * <ul>
 *   <li>{@link #DRAFT_CHANGED}：保存或删除草稿时，库中当前已保存草稿的规范文本与请求携带的 {@code expected_text} 不一致；</li>
 *   <li>{@link #DESIGN_CHANGED}：放弃设计时，设计内当前草稿全名清单（按设计内顺序）与请求携带的 {@code expected_drafts} 不一致。</li>
 * </ul>
 */
public enum TypeLibraryApiErrorCode {
    DRAFT_CHANGED,
    DESIGN_CHANGED
}
