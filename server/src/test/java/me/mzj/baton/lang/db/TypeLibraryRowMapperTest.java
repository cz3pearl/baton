package me.mzj.baton.lang.db;

import me.mzj.baton.lang.db.TypeLibraryKeys.FieldKey;
import me.mzj.baton.lang.db.TypeLibraryKeys.LiteralOwner;
import me.mzj.baton.lang.db.TypeLibraryKeys.TypeVersionKey;
import me.mzj.baton.lang.db.TypeLibraryRows.FieldRow;
import me.mzj.baton.lang.db.TypeLibraryRows.LiteralRefRow;
import me.mzj.baton.lang.db.TypeLibraryRows.MappedRowBatch;
import me.mzj.baton.lang.db.TypeLibraryRows.VersionChildrenRows;
import me.mzj.baton.lang.model.TypePackage;
import me.mzj.baton.lang.model.TypePackageReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 类型库行映射层与种子 SQL 生成器纯单元测试（无 Spring 依赖）：
 * <ul>
 *   <li>向前引用与自引用字段的两阶段占位更新（第一遍以合法 {@code value_mode='TYPE'} 占位满足 {@code chk_type_field_value_mode}，第二遍 {@code UPDATE} 为 {@code REF}）；</li>
 *   <li>按句法树提取类型字面量（跳过字符串引号内文字与自然语言/内置校验）；</li>
 *   <li>SQL 字符串单引号双写转义，以及遇到反斜杠或控制字符时直接报错且不写出任何输出文件。</li>
 * </ul>
 */
class TypeLibraryRowMapperTest {

    @Test
    void forwardAndSelfFieldReferencesUseValidTypePlaceholderBeforeDeferredRefUpdate() {
        String designJson = """
                {
                  "format": "baton-types/2",
                  "language_version": "9.15",
                  "package": "设计",
                  "design": {
                    "name": "引用顺序测试"
                  },
                  "types": [
                    {
                      "identifier": "def/sample/ref_order",
                      "name": "引用顺序",
                      "sentence": "{early_ref}{self_ref}{later_list}{backward_ref}。",
                      "fields": [
                        {
                          "identifier": "early_ref",
                          "name": "向前引用",
                          "quantity": "必填",
                          "ref_target": "later_list"
                        },
                        {
                          "identifier": "self_ref",
                          "name": "自引用",
                          "quantity": "可选",
                          "ref_target": "self_ref"
                        },
                        {
                          "identifier": "later_list",
                          "name": "后置列表",
                          "quantity": "列表",
                          "list_spec": {
                            "min_items": 1
                          },
                          "type": "def/core/text",
                          "description": "列表项"
                        },
                        {
                          "identifier": "backward_ref",
                          "name": "向后引用",
                          "quantity": "可选",
                          "ref_target": "later_list"
                        }
                      ]
                    }
                  ]
                }
                """;

        TypePackage pkg = TypePackageReader.read(designJson.getBytes(StandardCharsets.UTF_8));
        MappedRowBatch batch = TypeLibraryRowMapper.mapDesignPackage(pkg, Set.of());

        assertThat(batch.typeDefs())
                .extracting(TypeLibraryRows.TypeDefRow::fullName)
                .containsExactly("def/sample/ref_order");
        assertThat(batch.childrenByVersion()).hasSize(1);

        VersionChildrenRows children = batch.childrenByVersion().get(0);
        List<FieldRow> fields = children.fields();
        assertThat(fields).hasSize(4);

        // 1. early_ref（指向排在后面的 later_list）：第一遍必须是满足 chk_type_field_value_mode 的 TYPE + DRAFT 占位
        FieldRow early = fields.get(0);
        assertThat(early.identifier()).isEqualTo("early_ref");
        assertThat(early.valueMode()).isEqualTo(DbCodes.VALUE_MODE_TYPE);
        assertThat(early.typeRef()).isNotNull();
        assertThat(early.typeRef().kind()).isEqualTo(DbCodes.REF_KIND_DRAFT);
        assertThat(early.typeRef().typeDefRef().fullName()).isEqualTo("def/sample/ref_order");
        assertThat(early.refField()).isNull();
        assertThat(early.refParam()).isNull();

        // 2. self_ref（指向自己）：第一遍同样以 TYPE + DRAFT 合法占位
        FieldRow self = fields.get(1);
        assertThat(self.identifier()).isEqualTo("self_ref");
        assertThat(self.valueMode()).isEqualTo(DbCodes.VALUE_MODE_TYPE);
        assertThat(self.typeRef()).isNotNull();
        assertThat(self.typeRef().kind()).isEqualTo(DbCodes.REF_KIND_DRAFT);
        assertThat(self.typeRef().typeDefRef().fullName()).isEqualTo("def/sample/ref_order");
        assertThat(self.refField()).isNull();
        assertThat(self.refParam()).isNull();

        // 3. backward_ref（指向已插入的 later_list）：第一遍直接写 value_mode='REF' + refField
        FieldRow backward = fields.get(3);
        assertThat(backward.identifier()).isEqualTo("backward_ref");
        assertThat(backward.valueMode()).isEqualTo(DbCodes.VALUE_MODE_REF);
        assertThat(backward.typeRef()).isNull();
        assertThat(backward.refField()).isNotNull();
        assertThat(backward.refField().identifier()).isEqualTo("later_list");

        // 4. 第二遍回填列表恰好包含 early_ref -> later_list 与 self_ref -> self_ref
        TypeVersionKey vKey = TypeVersionKey.draft("def/sample/ref_order");
        assertThat(children.deferredFieldRefUpdates()).containsExactly(
                new TypeLibraryRows.DeferredFieldRefUpdate(
                        new FieldKey(vKey, "early_ref"),
                        new FieldKey(vKey, "later_list")
                ),
                new TypeLibraryRows.DeferredFieldRefUpdate(
                        new FieldKey(vKey, "self_ref"),
                        new FieldKey(vKey, "self_ref")
                )
        );

        // 5. 构造器本身禁止构造“value_mode='REF' 且两个引用目标均为空”的违规占位行
        assertThatThrownBy(() -> new FieldRow(
                vKey, 1, "bad_placeholder", "违规占位", DbCodes.QUANTITY_REQUIRED,
                null, null, DbCodes.VALUE_MODE_REF, null, null, null, null
        )).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("chk_type_field_value_mode");
    }

    @Test
    void extractsTypeLiteralsFromAstWhileIgnoringQuotedTextAndNaturalLanguageChecks() {
        String designJson = """
                {
                  "format": "baton-types/2",
                  "language_version": "9.15",
                  "package": "设计",
                  "design": {
                    "name": "字面量提取测试"
                  },
                  "types": [
                    {
                      "identifier": "def/sample/lit_host",
                      "name": "宿主",
                      "sentence": "{x}{child}。",
                      "fields": [
                        {
                          "identifier": "x",
                          "name": "项",
                          "quantity": "必填",
                          "type": "def/core/text",
                          "description": "文本项",
                          "field_checks": [
                            {
                              "scope": "本身",
                              "form": "表达式",
                              "content": "{x} 不等于 \\"def/core/boolean\\" 且 def/core/text 等于 def/sample/unver"
                            },
                            {
                              "scope": "本身",
                              "form": "自然语言",
                              "content": "自然语言中提到 def/core/number 不算类型字面量"
                            }
                          ]
                        },
                        {
                          "identifier": "child",
                          "name": "子项",
                          "quantity": "必填",
                          "type": "def/sample/sub@2",
                          "arguments": [
                            {
                              "param": "target_type",
                              "value": "def/core/time_point"
                            },
                            {
                              "param": "label_text",
                              "value": "\\"def/core/time_span\\""
                            }
                          ]
                        }
                      ],
                      "type_checks": [
                        {
                          "scope": "本身",
                          "form": "表达式",
                          "content": "def/sample/ext@3 不等于 def/core/boolean"
                        }
                      ]
                    }
                  ]
                }
                """;

        TypePackage pkg = TypePackageReader.read(designJson.getBytes(StandardCharsets.UTF_8));
        MappedRowBatch batch = TypeLibraryRowMapper.mapDesignPackage(pkg, Set.of());

        // 草稿表达式中不带版本引用的 def/sample/unver 也会自动补进需要登记的 STATIC type_def
        assertThat(batch.typeDefs())
                .extracting(TypeLibraryRows.TypeDefRow::fullName)
                .containsExactly("def/sample/lit_host", "def/sample/unver");

        List<LiteralRefRow> lits = batch.childrenByVersion().get(0).literalRefs();
        assertThat(lits)
                .extracting(LiteralRefRow::literalText)
                .containsExactly(
                        "def/core/text",
                        "def/sample/unver",
                        "def/core/time_point",
                        "def/sample/ext@3",
                        "def/core/boolean"
                );
        assertThat(lits.get(0).owner()).isInstanceOf(LiteralOwner.OfFieldCheck.class);
        assertThat(lits.get(2).owner()).isInstanceOf(LiteralOwner.OfFieldArg.class);
        assertThat(lits.get(3).owner()).isInstanceOf(LiteralOwner.OfTypeCheck.class);
    }

    @Test
    void sqlGeneratorDoublesSingleQuotesAndRejectsBackslashOrControlCharsWithoutWritingFile(
            @TempDir Path tempDir
    ) throws Exception {
        // 1. 单引号双写转义
        assertThat(BuiltinSeedSqlGenerator.sqlStr("it's 'quoted'")).isEqualTo("'it''s ''quoted'''");
        assertThat(BuiltinSeedSqlGenerator.sqlStr(null)).isEqualTo("NULL");

        // 2. 反斜杠与控制字符直接拒绝
        assertThatThrownBy(() -> BuiltinSeedSqlGenerator.sqlStr("a\\b"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("反斜杠");
        assertThatThrownBy(() -> BuiltinSeedSqlGenerator.sqlStr("line1\nline2"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("控制字符");
        assertThatThrownBy(() -> BuiltinSeedSqlGenerator.sqlStr("tab\there"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("控制字符");

        // 3. generateToFile 遇到含反斜杠的字符串时抛异常，且绝不写出目标文件
        Path badBuiltinJson = tempDir.resolve("bad-builtin.json");
        Path outSql = tempDir.resolve("should-not-exist.sql");
        Files.writeString(badBuiltinJson, """
                {
                  "format": "baton-types/2",
                  "language_version": "9.10",
                  "package": "内置",
                  "value_types": [
                    {
                      "identifier": "def/core/text",
                      "name": "文本",
                      "description": "含反斜杠\\\\的说明"
                    }
                  ],
                  "types": [
                    {
                      "identifier": "def/core/list_spec",
                      "name": "列表规格",
                      "sentence": "{min_items}",
                      "fields": [
                        {
                          "identifier": "min_items",
                          "name": "至少几项",
                          "quantity": "必填",
                          "type": "def/core/text",
                          "description": "说明"
                        }
                      ]
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);

        assertThatThrownBy(() -> BuiltinSeedSqlGenerator.generateToFile(badBuiltinJson, outSql))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("反斜杠");
        assertThat(Files.exists(outSql))
                .as("生成器因反斜杠报错退出时不得写出任何 SQL 文件")
                .isFalse();
    }
}
