package me.mzj.baton.lang.library;

import java.util.List;

/**
 * 放弃设计的结果：设计名，以及随之删除的草稿类型全名（按全名字典序）。
 */
public record AbandonResult(String design, List<String> deletedDrafts) {
}
