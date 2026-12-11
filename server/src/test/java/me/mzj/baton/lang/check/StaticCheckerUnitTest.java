package me.mzj.baton.lang.check;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import me.mzj.baton.lang.capability.CallContext;
import me.mzj.baton.lang.capability.CapabilityInputException;
import me.mzj.baton.lang.cases.CheckCapabilities;
import me.mzj.baton.lang.cases.DefaultCapabilities;
import me.mzj.baton.lang.cases.SampleFiles;
import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.DefPosition;
import me.mzj.baton.lang.lex.DefTargetType;
import me.mzj.baton.lang.lex.Identifier;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.model.ArgumentDef;
import me.mzj.baton.lang.model.CatalogEntry;
import me.mzj.baton.lang.model.CheckDef;
import me.mzj.baton.lang.model.CheckForm;
import me.mzj.baton.lang.model.CheckScope;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.InMemoryTypeCatalog;
import me.mzj.baton.lang.model.ListSpec;
import me.mzj.baton.lang.model.ParamDef;
import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.model.RefTarget;
import me.mzj.baton.lang.model.TypePackage;
import me.mzj.baton.lang.model.TypePackageReader;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 静态检查器单元测试：样例集零报错里程碑、阶段 7 无标识符动态定义数据预留入口、
 * 定义字段路径推导、报错成员精确下标路径、以及内存目录与 finalized 输入校验。
 */
class StaticCheckerUnitTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void samplePackagesSamplesAndGoalPassCheckDesignWithZeroErrors() throws Exception {
        for (String sampleName : List.of("samples.json", "goal.json")) {
            TypePackage pkg = TypePackageReader.read(SampleFiles.readSampleBytes(sampleName));
            InMemoryTypeCatalog catalog = InMemoryTypeCatalog.withBuiltins();
            catalog.loadPackage(pkg);

            CheckResult directResult = StaticChecker.checkDesignPackage(pkg, catalog);
            assertThat(directResult.isClean())
                    .as(sampleName + " 直接静态检查应零报错")
                    .isTrue();

            CallContext ctx = DefaultCapabilities.registry().newCallContext();
            JsonNode out = ctx.call(
                    CheckCapabilities.CHECK_DESIGN,
                    MAPPER.readTree("{\"sample\": \"" + sampleName + "\"}")
            );
            assertThat(out.path("ok").path("errors")).isEmpty();
        }
    }

    @Test
    void definitionDataWithoutIdentifierSupportsFullSingleTypeS10AndV6ChecksAndDefinitionSubfieldPaths() {
        InMemoryTypeCatalog catalog = InMemoryTypeCatalog.withBuiltins();

        // 已定稿版本：item@1、item@2，以及接收按引用列表参数的 picker@1（内部引用 item@1）
        CompositeTypeDef itemDef = new CompositeTypeDef(
                new StaticTypeRef("def/x/item", null),
                "条目",
                null,
                List.of(),
                "{title}",
                List.of(new FieldDef(
                        Identifier.parse("title"),
                        "标题",
                        Quantity.REQUIRED,
                        null,
                        new BuiltinTypeRef("def/core/text"),
                        null,
                        List.of(),
                        "条目名称",
                        List.of()
                )),
                List.of()
        );
        catalog.addFinalized(new CatalogEntry.FinalizedEntry(1, false, itemDef));
        catalog.addFinalized(new CatalogEntry.FinalizedEntry(2, false, itemDef));

        CompositeTypeDef pickerV1 = new CompositeTypeDef(
                new StaticTypeRef("def/x/picker", null),
                "选择器",
                null,
                List.of(
                        new ParamDef(
                                Identifier.parse("pool"),
                                "候选池",
                                Quantity.LIST,
                                new BuiltinTypeRef("def/core/text")
                        ),
                        new ParamDef(
                                Identifier.parse("old_item"),
                                "旧版项",
                                Quantity.REQUIRED,
                                new StaticTypeRef("def/x/item", 1)
                        )
                ),
                "{picked}，{snap}",
                List.of(
                        new FieldDef(
                                Identifier.parse("picked"),
                                "所选项",
                                Quantity.REQUIRED,
                                null,
                                null,
                                new RefTarget(true, Identifier.parse("pool")),
                                List.of(),
                                "从候选池选出的一项",
                                List.of()
                        ),
                        new FieldDef(
                                Identifier.parse("snap"),
                                "快照",
                                Quantity.REQUIRED,
                                null,
                                new BuiltinTypeRef("def/core/text"),
                                null,
                                List.of(),
                                "快照说明",
                                List.of(new CheckDef(
                                        CheckScope.SELF,
                                        CheckForm.NATURAL,
                                        "关联 {$old_item}"
                                ))
                        )
                ),
                List.of()
        );
        catalog.addFinalized(new CatalogEntry.FinalizedEntry(1, false, pickerV1));

        DefTargetType hostPos = DefPosition.parse("dyn/goal[r01]/scene_structure").type();

        // 1. 正例：无标识符定义数据（identifier == null），且校验表达式沿路径访问定义字段子字段 {kind.base}
        CompositeTypeDef cleanDefData = new CompositeTypeDef(
                null,
                "动态场景结构",
                "运行时生成的场景结构定义数据",
                List.of(),
                "{kind}，{label}",
                List.of(
                        new FieldDef(
                                Identifier.parse("kind"),
                                "指标形式",
                                Quantity.REQUIRED,
                                null,
                                new BuiltinTypeRef("def/core/value_type_def"),
                                null,
                                List.of(),
                                "指标值类型定义",
                                List.of(new CheckDef(
                                        CheckScope.SELF,
                                        CheckForm.EXPRESSION,
                                        "{kind.base} 等于 def/core/number"
                                ))
                        ),
                        new FieldDef(
                                Identifier.parse("label"),
                                "说明文字",
                                Quantity.REQUIRED,
                                null,
                                new BuiltinTypeRef("def/core/text"),
                                null,
                                List.of(),
                                "场景标签",
                                List.of()
                        )
                ),
                List.of()
        );
        CheckResult cleanRes = StaticChecker.checkDefinitionData(cleanDefData, hostPos, catalog);
        assertThat(cleanRes.isClean()).isTrue();

        // 2. 反例：无标识符定义数据同时触发 S1、S7(缺参)、S10(按引用参数传集合字面量)、S12({kind.base} 与数值比较)、V6(item@2 与 picker@1 内的 item@1 冲突)
        CompositeTypeDef badDefData = new CompositeTypeDef(
                null,
                "违规动态结构",
                null,
                List.of(),
                "{kind}，{cur_item}",
                List.of(
                        new FieldDef(
                                Identifier.parse("kind"),
                                "指标形式",
                                Quantity.REQUIRED,
                                null,
                                new BuiltinTypeRef("def/core/value_type_def"),
                                null,
                                List.of(),
                                "指标值类型定义",
                                List.of(new CheckDef(
                                        CheckScope.SELF,
                                        CheckForm.EXPRESSION,
                                        "{kind.base} 等于 1"
                                ))
                        ),
                        new FieldDef(
                                Identifier.parse("cur_item"),
                                "当前项",
                                Quantity.REQUIRED,
                                null,
                                new StaticTypeRef("def/x/item", 2),
                                null,
                                List.of(),
                                null,
                                List.of()
                        ),
                        new FieldDef(
                                Identifier.parse("choose"),
                                "挑选器",
                                Quantity.REQUIRED,
                                null,
                                new StaticTypeRef("def/x/picker", 1),
                                null,
                                List.of(new ArgumentDef(Identifier.parse("pool"), "{\"甲\", \"乙\"}")),
                                null,
                                List.of()
                        )
                ),
                List.of()
        );

        CheckResult badRes = StaticChecker.checkDefinitionData(badDefData, hostPos, catalog);
        assertThat(badRes.errors())
                .extracting(e -> e.rule() + "@" + e.atText() + ":" + e.sourcePath())
                .containsExactly(
                        "S1@dyn/goal[r01]/scene_structure#choose:fields.2",
                        "S10@dyn/goal[r01]/scene_structure#choose/传参$pool:fields.2.arguments.0",
                        "S12@dyn/goal[r01]/scene_structure#kind/字段校验1:fields.0.field_checks.0",
                        "S7@dyn/goal[r01]/scene_structure#choose/传参$old_item:fields.2",
                        "V6@dyn/goal[r01]/scene_structure:"
                );
    }

    @Test
    void errorSourcePathsDistinguishIdenticalDuplicateFieldsAndMissingArguments() {
        String pkgJson = """
                {
                  "format": "baton-types/2",
                  "language_version": "9.15",
                  "package": "设计",
                  "design": { "name": "定位路径核验" },
                  "types": [
                    {
                      "identifier": "def/t/a",
                      "name": "甲",
                      "sentence": "{x}，{c}",
                      "fields": [
                        {
                          "identifier": "x",
                          "name": "同名字段",
                          "quantity": "必填",
                          "type": "def/core/text",
                          "description": "说明",
                          "field_checks": [
                            { "scope": "本身", "form": "表达式", "content": "{x} 等于 {nothing}" }
                          ]
                        },
                        {
                          "identifier": "x",
                          "name": "同名字段",
                          "quantity": "必填",
                          "type": "def/core/text",
                          "description": "说明",
                          "field_checks": [
                            { "scope": "本身", "form": "表达式", "content": "{x} 等于 {nothing}" }
                          ]
                        },
                        {
                          "identifier": "c",
                          "name": "子项",
                          "quantity": "必填",
                          "type": "def/t/callee"
                        }
                      ]
                    },
                    {
                      "identifier": "def/t/callee",
                      "name": "被调",
                      "params": [
                        { "identifier": "req", "name": "必传", "quantity": "必填", "type": "def/core/text" }
                      ],
                      "sentence": "{v}",
                      "fields": [
                        {
                          "identifier": "v",
                          "name": "值",
                          "quantity": "必填",
                          "type": "def/core/text",
                          "description": "说明",
                          "field_checks": [
                            { "scope": "本身", "form": "表达式", "content": "{v} 等于 {$req}" }
                          ]
                        }
                      ]
                    }
                  ]
                }
                """;
        TypePackage pkg = TypePackageReader.read(pkgJson);
        InMemoryTypeCatalog catalog = InMemoryTypeCatalog.withBuiltins();
        catalog.loadPackage(pkg);

        CheckResult result = StaticChecker.checkDesignPackage(pkg, catalog);
        assertThat(result.errors())
                .extracting(e -> e.rule() + "@" + e.atText() + "->" + e.sourcePath())
                .containsExactly(
                        "S11@def/t/a#x/字段校验1->types.0.fields.0.field_checks.0",
                        "S20@def/t/a#x->types.0.fields.1",
                        "S20@def/t/a#x->types.0.fields.1",
                        "S7@def/t/a#c/传参$req->types.0.fields.2"
                );
    }

    @Test
    void finalizedValidationRejectsDeprecatedFalseForwardVersionRefsAndUnlockedStaticRefs() throws Exception {
        String validPkg = """
                {
                  "format": "baton-types/2",
                  "language_version": "9.15",
                  "package": "设计",
                  "design": { "name": "测试" },
                  "types": [
                    {
                      "identifier": "def/t/a",
                      "name": "甲",
                      "sentence": "{x}",
                      "fields": [
                        { "identifier": "x", "name": "x名", "quantity": "必填", "type": "def/core/text", "description": "说明" }
                      ]
                    }
                  ]
                }
                """;

        // 1. deprecated: false 不合法（未标时不写，写了只能是 true）
        String deprecatedFalseInput = """
                {
                  "package": %s,
                  "finalized": [
                    {
                      "identifier": "def/x/ext",
                      "version": 1,
                      "deprecated": false,
                      "name": "外部",
                      "sentence": "{v}",
                      "fields": [
                        { "identifier": "v", "name": "v名", "quantity": "必填", "type": "def/core/text", "description": "说明" }
                      ]
                    }
                  ]
                }
                """.formatted(validPkg);
        assertThatThrownBy(() -> CheckCapabilities.readAndValidateFinalized(MAPPER.readTree(deprecatedFalseInput)))
                .isInstanceOf(CapabilityInputException.class)
                .hasMessageContaining("deprecated");

        // 2. 引用排在后面的 finalized 条目不合法
        String forwardRefInput = """
                {
                  "package": %s,
                  "finalized": [
                    {
                      "identifier": "def/x/upper",
                      "version": 1,
                      "name": "上层",
                      "sentence": "{sub}",
                      "fields": [
                        { "identifier": "sub", "name": "下层", "quantity": "必填", "type": "def/x/lower@1" }
                      ]
                    },
                    {
                      "identifier": "def/x/lower",
                      "version": 1,
                      "name": "下层",
                      "sentence": "{v}",
                      "fields": [
                        { "identifier": "v", "name": "v名", "quantity": "必填", "type": "def/core/text", "description": "说明" }
                      ]
                    }
                  ]
                }
                """.formatted(validPkg);
        assertThatThrownBy(() -> CheckCapabilities.readAndValidateFinalized(MAPPER.readTree(forwardRefInput)))
                .isInstanceOf(CapabilityInputException.class)
                .hasMessageContaining("def/x/lower@1");

        // 3. finalized 内部出现未锁定版本号的静态类型引用不合法
        String unlockedStaticRefInput = """
                {
                  "package": %s,
                  "finalized": [
                    {
                      "identifier": "def/x/ext",
                      "version": 1,
                      "name": "外部",
                      "sentence": "{v}",
                      "fields": [
                        { "identifier": "v", "name": "v名", "quantity": "必填", "type": "def/x/other" }
                      ]
                    }
                  ]
                }
                """.formatted(validPkg);
        assertThatThrownBy(() -> CheckCapabilities.readAndValidateFinalized(MAPPER.readTree(unlockedStaticRefInput)))
                .isInstanceOf(CapabilityInputException.class)
                .hasMessageContaining("def/x/other");

        // 4. deprecated: true 且引用排在前面的版本 -> 合法通过
        String validFinalizedInput = """
                {
                  "package": %s,
                  "finalized": [
                    {
                      "identifier": "def/x/lower",
                      "version": 1,
                      "deprecated": true,
                      "name": "下层",
                      "sentence": "{v}",
                      "fields": [
                        { "identifier": "v", "name": "v名", "quantity": "必填", "type": "def/core/text", "description": "说明" }
                      ]
                    },
                    {
                      "identifier": "def/x/upper",
                      "version": 1,
                      "upgrade_reason": "级联",
                      "causes": ["def/x/lower@1"],
                      "name": "上层",
                      "sentence": "{sub}",
                      "fields": [
                        { "identifier": "sub", "name": "下层", "quantity": "必填", "type": "def/x/lower@1" }
                      ]
                    }
                  ]
                }
                """.formatted(validPkg);
        List<CatalogEntry.FinalizedEntry> parsedFin =
                CheckCapabilities.readAndValidateFinalized(MAPPER.readTree(validFinalizedInput));
        assertThat(parsedFin).hasSize(2);
        assertThat(parsedFin.get(0).deprecated()).isTrue();
    }
}
