package me.mzj.baton.lang.library;

import me.mzj.baton.lang.cases.DbCapabilities.SandboxSession;
import me.mzj.baton.lang.cases.H2SandboxDatabase;
import me.mzj.baton.lang.library.state.LibraryStateSeeder;
import me.mzj.baton.lang.model.LanguageVersion;
import me.mzj.baton.lang.model.TypePackageReader;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 类型库导入导出与 {@code ai-pack} 的内核单元测试（计划 2.7，零 Spring 依赖）。
 */
class DesignLibraryIoTest {

    @Test
    void mixedDraftRowLanguageVersionsStillExportPreviewAndFinalizeNormally() throws Exception {
        String seedJson = """
                {
                  "designs": [
                    {
                      "name": "跨版本草稿设计",
                      "description": "含历史 9.10 与当前 9.15 草稿行",
                      "status": "进行中",
                      "types": [
                        {
                          "identifier": "def/m/lower",
                          "name": "下层",
                          "sentence": "{v}。",
                          "fields": [
                            {
                              "identifier": "v",
                              "name": "值",
                              "quantity": "必填",
                              "type": "def/core/number",
                              "description": "数值说明"
                            }
                          ]
                        },
                        {
                          "identifier": "def/m/upper",
                          "name": "上层",
                          "sentence": "{sub}。",
                          "fields": [
                            {
                              "identifier": "sub",
                              "name": "子项",
                              "quantity": "必填",
                              "type": "def/m/lower"
                            }
                          ]
                        }
                      ]
                    }
                  ]
                }
                """;
        try (SandboxSession session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            LibraryStateSeeder.seed(ds, new com.fasterxml.jackson.databind.ObjectMapper().readTree(seedJson));

            // 手工把第一份草稿行的 language_version 改为历史版本 9.10，第二份保持 9.15
            try (Connection conn = ds.getConnection();
                 PreparedStatement ps = conn.prepareStatement(
                         "UPDATE type_version SET language_version = '9.10' "
                                 + "WHERE status = 'DRAFT' AND package_seq = 1")) {
                assertThat(ps.executeUpdate()).isEqualTo(1);
            }

            DesignLibrary library = new DesignLibrary(ds);

            // 1. 导出正常完成，language_version 统一为当前规范版本 9.15
            ExportResult exported = library.exportDesign("跨版本草稿设计");
            assertThat(exported.designPackage().languageVersion()).isEqualTo(LanguageVersion.CURRENT);
            assertThat(exported.designPackage().types()).hasSize(2);
            assertThat(exported.references()).isEmpty();

            // 2. 级联预演正常完成且不改库状态
            FinalizeResult previewed = library.previewDesign("跨版本草稿设计");
            assertThat(previewed.finalized()).isTrue();
            assertThat(previewed.versions()).hasSize(2);

            // 3. 正式定稿正常完成，结果与预演一致
            FinalizeResult finalized = library.finalizeDesign("跨版本草稿设计");
            assertThat(finalized.finalized()).isTrue();
            assertThat(finalized.versions()).hasSize(2);
        }
    }

    @Test
    void classpathAiInstructionsMatchesRepoSourceFileByteForByte() throws Exception {
        Path repoFile = findRepoRoot().resolve("docs/design/types/ai-instructions.txt");
        byte[] repoBytes = Files.readAllBytes(repoFile);

        byte[] classpathBytes;
        try (InputStream in = AiPackBuilder.class.getResourceAsStream(AiPackBuilder.INSTRUCTIONS_CLASSPATH_RESOURCE)) {
            assertThat(in).as("类路径必须包含 " + AiPackBuilder.INSTRUCTIONS_CLASSPATH_RESOURCE).isNotNull();
            classpathBytes = in.readAllBytes();
        }
        assertThat(classpathBytes).isEqualTo(repoBytes);
        assertThat(AiPackBuilder.instructionsText())
                .contains("要引用参考里没有的外部类型时，先问我它的全名和最新版本号，不要猜。");
    }

    @Test
    void aiPackBuilderFormatsDesignWithExternalReferenceAndWithoutReferences() throws Exception {
        String seedJson = """
                {
                  "finalized": [
                    {
                      "identifier": "def/ext/dept",
                      "version": 1,
                      "upgrade_reason": "自身修改",
                      "deprecated": true,
                      "name": "部门",
                      "sentence": "部门{title}。",
                      "fields": [
                        {
                          "identifier": "title",
                          "name": "部门名称",
                          "quantity": "必填",
                          "type": "def/core/text",
                          "description": "部门的全称"
                        }
                      ]
                    }
                  ],
                  "designs": [
                    {
                      "name": "人员排班设计",
                      "description": "引用外部部门类型的小设计",
                      "status": "进行中",
                      "types": [
                        {
                          "identifier": "def/hr/member",
                          "name": "排班成员",
                          "sentence": "{person_name}隶属{dept}。",
                          "fields": [
                            {
                              "identifier": "person_name",
                              "name": "姓名",
                              "quantity": "必填",
                              "type": "def/core/text",
                              "description": "成员姓名"
                            },
                            {
                              "identifier": "dept",
                              "name": "所属部门",
                              "quantity": "必填",
                              "type": "def/ext/dept@1"
                            }
                          ]
                        }
                      ]
                    },
                    {
                      "name": "纯独立设计",
                      "status": "进行中",
                      "types": [
                        {
                          "identifier": "def/hr/tag",
                          "name": "标签",
                          "sentence": "{label}。",
                          "fields": [
                            {
                              "identifier": "label",
                              "name": "标签名",
                              "quantity": "必填",
                              "type": "def/core/text",
                              "description": "标签文字"
                            }
                          ]
                        }
                      ]
                    }
                  ]
                }
                """;
        try (SandboxSession session = H2SandboxDatabase.open(true)) {
            DataSource ds = session.dataSource();
            LibraryStateSeeder.seed(ds, new com.fasterxml.jackson.databind.ObjectMapper().readTree(seedJson));
            DesignLibrary library = new DesignLibrary(ds);

            String withRefPack = AiPackBuilder.build(library.exportDesign("人员排班设计"));
            assertThat(withRefPack)
                    .startsWith(AiPackBuilder.instructionsText() + "\n\n" + AiPackBuilder.CURRENT_PACKAGE_HEADER + "\n\n```json\n")
                    .contains(AiPackBuilder.REFERENCES_HEADER + "\n\n```json\n[\n  {\n    \"identifier\": \"def/ext/dept\",\n    \"version\": 1,")
                    .doesNotContain("upgrade_reason")
                    .doesNotContain("deprecated")
                    .endsWith("\n\n" + AiPackBuilder.USER_REQUEST_LINE + "\n");

            // 提取“当前设计包如下：”之后的 JSON 代码块并确认可原样经 TypePackageReader 读回
            int pkgHeaderPos = withRefPack.indexOf(AiPackBuilder.CURRENT_PACKAGE_HEADER);
            int firstFence = withRefPack.indexOf("```json\n", pkgHeaderPos) + "```json\n".length();
            int firstEnd = withRefPack.indexOf("\n```", firstFence);
            String embeddedPkgJson = withRefPack.substring(firstFence, firstEnd);
            assertThat(TypePackageReader.read(embeddedPkgJson).design().name()).isEqualTo("人员排班设计");

            String noRefPack = AiPackBuilder.build(library.exportDesign("纯独立设计"));
            assertThat(noRefPack)
                    .contains("\n\n" + AiPackBuilder.EMPTY_REFERENCES_LINE + "\n\n" + AiPackBuilder.USER_REQUEST_LINE + "\n")
                    .doesNotContain(AiPackBuilder.REFERENCES_HEADER);
        }
    }

    private static Path findRepoRoot() {
        Path cur = Path.of("").toAbsolutePath();
        while (cur != null) {
            if (Files.isRegularFile(cur.resolve("docs/design/types/ai-instructions.txt"))) {
                return cur;
            }
            cur = cur.getParent();
        }
        throw new IllegalStateException("未找到仓库根目录");
    }
}
