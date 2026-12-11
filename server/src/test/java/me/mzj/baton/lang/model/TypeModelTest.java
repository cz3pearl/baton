package me.mzj.baton.lang.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.CapabilityInputException;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.SampleFiles;
import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.Identifier;
import me.mzj.baton.lang.lex.TypeRef;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 计划 1.3 定义模型、手写规范打印器、严格读入边界、内置类型与内存类型目录单元测试。
 */
class TypeModelTest {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    @Test
    void canonicalPrinterEscapesControlCharactersAndPreservesUtf8AndKeyOrder() throws Exception {
        StringBuilder sb = new StringBuilder();
        CanonicalJsonPrinter.appendEscapedString(
                sb,
                "中文/斜杠\"引号\\反斜杠\b\f\n\r\t\u0000\u0007\u001f"
        );
        assertThat(sb.toString())
                .isEqualTo("\"中文/斜杠\\\"引号\\\\反斜杠\\b\\f\\n\\r\\t\\u0000\\u0007\\u001f\"");

        ObjectMapper mapper = new ObjectMapper();
        ObjectNode obj = (ObjectNode) mapper.readTree("{\"z_last\": 1, \"a_first\": [\"甲\", \"乙\"]}");
        assertThat(CanonicalJsonPrinter.printJsonNode(obj)).isEqualTo("""
                {
                  "z_last": 1,
                  "a_first": [
                    "甲",
                    "乙"
                  ]
                }
                """);
    }

    @Test
    void threeOfficialSamplePackagesRoundtripByteForByte() {
        for (String sampleName : List.of("builtin.json", "samples.json", "goal.json")) {
            byte[] originalBytes = SampleFiles.readSampleBytes(sampleName);
            String originalText = SampleFiles.readSampleTextUtf8(sampleName);

            TypePackage pkg = TypePackageReader.read(originalBytes);
            String writtenText = TypePackageWriter.write(pkg);

            assertThat(writtenText)
                    .as("样例文件 " + sampleName + " 读入再写出应逐字不变")
                    .isEqualTo(originalText);
            assertThat(writtenText.getBytes(StandardCharsets.UTF_8))
                    .isEqualTo(originalBytes);
        }
    }

    @Test
    void readerRejectsBomMalformedUtf8TrailingTokensNonFiniteAndFloatOrNegZeroIntegers() {
        String minimalValid = """
                {
                  "format": "baton-types/2",
                  "language_version": "9.15",
                  "package": "设计",
                  "design": {
                    "name": "最小"
                  },
                  "types": [
                    {
                      "identifier": "def/m/one",
                      "name": "一",
                      "sentence": "{xs}",
                      "fields": [
                        {
                          "identifier": "xs",
                          "name": "列表项",
                          "quantity": "列表",
                          "list_spec": {
                            "min_items": 0
                          },
                          "type": "def/core/text",
                          "description": "说明"
                        }
                      ]
                    }
                  ]
                }
                """;

        // 1. UTF-8 BOM (EF BB BF) 与字符串首字符 U+FEFF -> FORMAT_STRUCTURE_INVALID
        byte[] bodyBytes = minimalValid.getBytes(StandardCharsets.UTF_8);
        byte[] withBom = new byte[bodyBytes.length + 3];
        withBom[0] = (byte) 0xEF;
        withBom[1] = (byte) 0xBB;
        withBom[2] = (byte) 0xBF;
        System.arraycopy(bodyBytes, 0, withBom, 3, bodyBytes.length);
        assertModelError(() -> TypePackageReader.read(withBom), ModelErrorCode.FORMAT_STRUCTURE_INVALID);
        assertModelError(() -> TypePackageReader.read("\uFEFF" + minimalValid), ModelErrorCode.FORMAT_STRUCTURE_INVALID);

        // 2. 非法 UTF-8 字节 -> FORMAT_STRUCTURE_INVALID
        assertModelError(
                () -> TypePackageReader.read(new byte[]{(byte) 0xFF, (byte) 0xFE}),
                ModelErrorCode.FORMAT_STRUCTURE_INVALID
        );

        // 3. JSON 根对象之后有多余内容、或出现 NaN / Infinity -> FORMAT_STRUCTURE_INVALID
        assertModelError(
                () -> TypePackageReader.read(minimalValid + " trailing"),
                ModelErrorCode.FORMAT_STRUCTURE_INVALID
        );
        assertModelError(
                () -> TypePackageReader.read(minimalValid.replace("\"min_items\": 0", "\"min_items\": NaN")),
                ModelErrorCode.FORMAT_STRUCTURE_INVALID
        );
        assertModelError(
                () -> TypePackageReader.read(minimalValid.replace("\"min_items\": 0", "\"min_items\": Infinity")),
                ModelErrorCode.FORMAT_STRUCTURE_INVALID
        );

        // 4. 项数写成 1.0、1e2、-0 均不算非负整数 -> FORMAT_VALUE_INVALID
        for (String badIntLiteral : List.of("1.0", "1e2", "-0")) {
            String mutated = minimalValid.replace("\"min_items\": 0", "\"min_items\": " + badIntLiteral);
            assertModelError(() -> TypePackageReader.read(mutated), ModelErrorCode.FORMAT_VALUE_INVALID);
        }
    }

    @Test
    void compositeTypeDefSupportsNullIdentifierForDynamicDataAndValueTypeDefStoresRawStrings() {
        FieldDef field = new FieldDef(
                Identifier.parse("amount"),
                "金额",
                Quantity.REQUIRED,
                null,
                TypeRef.parse("def/core/number"),
                null,
                List.of(),
                "口径：元",
                List.of()
        );
        CompositeTypeDef dynamicComposite = new CompositeTypeDef(
                null,
                "动态复合定义",
                null,
                List.of(),
                "{amount}。",
                List.of(field),
                List.of()
        );
        assertThat(dynamicComposite.identifier()).isNull();
        assertThatThrownBy(() -> new TypePackage(
                LanguageVersion.CURRENT,
                PackageKind.DESIGN,
                new DesignInfo("设计", null),
                List.of(),
                List.of(dynamicComposite)
        )).isInstanceOf(IllegalArgumentException.class);

        ValueTypeDef valueTypeDef = new ValueTypeDef(
                "level",
                "优先级",
                TypeRef.parse("def/core/text"),
                List.of("\"高\"", "\"低\""),
                true,
                null,
                null
        );
        assertThat(valueTypeDef.readableName()).isEqualTo("level");
        assertThat(valueTypeDef.options()).containsExactly("\"高\"", "\"低\"");
        assertThat(valueTypeDef.optionsOrdered()).isTrue();
    }

    @Test
    void builtinTypesLoadsStrictlyFromClasspathAndCatalogEnforcesUniquenessAndDesignScope() {
        TypePackage builtin = BuiltinTypes.packageDef();
        assertThat(builtin.packageKind()).isEqualTo(PackageKind.BUILTIN);
        assertThat(builtin.valueTypes()).hasSize(7);
        assertThat(builtin.types()).hasSize(7);

        // 类路径中资源不存在时明确报错，不做静默兜底
        assertThatThrownBy(() -> BuiltinTypes.loadFromClasspath("/baton/types/no-such-builtin.json"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("/baton/types/no-such-builtin.json");

        InMemoryTypeCatalog catalog = InMemoryTypeCatalog.withBuiltins();
        TypePackage samples = TypePackageReader.read(SampleFiles.readSampleBytes("samples.json"));
        catalog.loadPackage(samples);

        assertThat(catalog.findBuiltin(new BuiltinTypeRef("def/core/number"))).isPresent();
        assertThat(catalog.findByName("def/sample/basic/person"))
                .isPresent()
                .get()
                .extracting(CatalogEntry::status)
                .isEqualTo(TypeStatus.DRAFT);
        assertThat(catalog.findDraft("def/sample/basic/person", samples.design().name())).isPresent();
        assertThat(catalog.findDraft("def/sample/basic/person", "别的设计")).isEmpty();
        assertThat(catalog.findByName("def/sample/basic/person@1")).isEmpty();

        // 重复装入同名类型必须拒绝
        assertThatThrownBy(() -> catalog.loadPackage(samples))
                .isInstanceOf(DuplicateTypeException.class);
    }

    @Test
    void sampleFilesRejectPathTraversalAndCaseRunnerShowsSideBySideTextsOnTextOfMismatch() {
        for (String illegalName : List.of("", "../", "../goal.json", "..", ".", "sub/goal.json", "a\\b.json", "missing.json")) {
            assertThatThrownBy(() -> SampleFiles.resolveSampleFile(illegalName))
                    .as("非法或不存在的样例文件名应抛 CapabilityInputException: " + illegalName)
                    .isInstanceOf(CapabilityInputException.class);
        }

        CaseRunner runner = CaseRunner.createDefault();

        // 1. 用例中写非法 sample 路径 -> 运行器捕获并报“运行异常：CapabilityInputException: ...”
        CaseGroupFile.CaseItem badSampleCase = new CaseGroupFile.CaseItem(
                "TC-MODEL-998",
                "model.roundtrip",
                List.of("SAMPLE/测试"),
                "路径穿越样例",
                NF.objectNode().put("sample", "../goal.json"),
                NF.objectNode().set("ok", NF.objectNode().put("text_of", "input"))
        );
        CaseRunner.CaseRunResult badSampleRes = runner.runCase(badSampleCase);
        assertThat(badSampleRes.passed()).isFalse();
        assertThat(badSampleRes.failureReason()).startsWith("运行异常：CapabilityInputException:");

        // 2. text_of 比较失败时：expectedDisplay 为期望原文，actualDisplay 为实际写出的多行文本
        String compactInput = "{\"format\":\"baton-types/2\",\"language_version\":\"9.5\",\"package\":\"设计\","
                + "\"design\":{\"name\":\"甲\"},\"types\":[{\"identifier\":\"def/m/a\",\"name\":\"甲\","
                + "\"sentence\":\"{x}\",\"fields\":[{\"identifier\":\"x\",\"name\":\"项\",\"quantity\":\"必填\","
                + "\"type\":\"def/core/text\",\"description\":\"说明\"}]}]}";
        CaseGroupFile.CaseItem mismatchCase = new CaseGroupFile.CaseItem(
                "TC-MODEL-999",
                "model.roundtrip",
                List.of("CANON/测试"),
                "紧凑原文与规范写出不同",
                NF.objectNode().put("text", compactInput),
                NF.objectNode().set("ok", NF.objectNode().put("text_of", "input"))
        );
        CaseRunner.CaseRunResult mismatchRes = runner.runCase(mismatchCase, Map.of("TC-MODEL-999", mismatchCase));
        assertThat(mismatchRes.passed()).isFalse();
        assertThat(mismatchRes.failureReason()).isEqualTo("结果与期望不一致");
        assertThat(mismatchRes.expectedDisplay()).isEqualTo(compactInput);
        assertThat(mismatchRes.actualDisplay())
                .startsWith("{\n  \"format\": \"baton-types/2\",\n")
                .endsWith("\n}\n");
    }

    private static void assertModelError(Runnable action, ModelErrorCode expectedCode) {
        assertThatThrownBy(action::run)
                .isInstanceOf(ModelFormatException.class)
                .extracting(ex -> ((ModelFormatException) ex).code())
                .isEqualTo(expectedCode);
    }
}
