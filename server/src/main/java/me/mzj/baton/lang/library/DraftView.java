package me.mzj.baton.lang.library;

import me.mzj.baton.lang.model.CompositeTypeDef;

/**
 * 新建或保存草稿后的返回：设计名，以及从库表读回的草稿定义。
 */
public record DraftView(String design, CompositeTypeDef entry) {
}
