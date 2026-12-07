package me.mzj.baton.concept;

public enum ValidationRule {
    V1("V1", "概念至少有一个要素"),
    V2("V2", "定义句里的每个槽位都对应本概念的一个要素（不能有多余的槽位）"),
    V3("V3", "本概念的每个要素都在定义句里有槽位（不能漏掉要素）"),
    V4("V4", "每个槽位在定义句里只出现一次（不能重复）"),
    V5("V5", "同一概念内，要素标识不重复，要素名称也不重复"),
    V6("V6", "下一层必须指向目录里存在的概念版本，且沿链接展开的同一路径上同一概念不能重复出现；同一个环只报一次");

    private final String code;
    private final String description;

    ValidationRule(String code, String description) {
        this.code = code;
        this.description = description;
    }

    public String code() {
        return code;
    }

    public String description() {
        return description;
    }
}
