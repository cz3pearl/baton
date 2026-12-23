package me.mzj.baton.lang.src;

import java.util.Objects;
import java.util.Optional;

/**
 * 执行素材文档来源枚举（规范一、3，五、3，五、13，五、15，库表 {@code run_material_doc.source_kind}）：
 * 维护数据库存储码与规范 JSON 中文名称的唯一双向映射。
 */
public enum MaterialSourceKind {
    RAW_DATA("RAW_DATA", "原始数据"),
    USER_SUPPLEMENT("USER_SUPPLEMENT", "用户补充");

    private final String code;
    private final String label;

    MaterialSourceKind(String code, String label) {
        this.code = Objects.requireNonNull(code, "code");
        this.label = Objects.requireNonNull(label, "label");
    }

    public String code() {
        return code;
    }

    public String label() {
        return label;
    }

    public static MaterialSourceKind fromCode(String code) {
        if (code == null) {
            throw new IllegalArgumentException("素材文档来源存储码不能为空");
        }
        for (MaterialSourceKind kind : values()) {
            if (kind.code.equals(code)) {
                return kind;
            }
        }
        throw new IllegalArgumentException("未知的素材文档来源存储码: " + code);
    }

    public static Optional<MaterialSourceKind> tryFromLabel(String label) {
        if (label == null) {
            return Optional.empty();
        }
        for (MaterialSourceKind kind : values()) {
            if (kind.label.equals(label)) {
                return Optional.of(kind);
            }
        }
        return Optional.empty();
    }
}
