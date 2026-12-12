package me.mzj.baton.lang.db;

import com.fasterxml.jackson.databind.JsonNode;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.H2SandboxDatabase;
import me.mzj.baton.lang.cases.SampleFiles;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.model.FinalizedEntryReader;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;
import me.mzj.baton.lang.model.FinalizedEntryWriter;
import me.mzj.baton.lang.model.ModelFormatException;
import me.mzj.baton.lang.model.PackageKind;
import me.mzj.baton.lang.model.TypePackage;
import me.mzj.baton.lang.model.TypePackageReader;
import me.mzj.baton.lang.model.TypePackageWriter;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 计划 2.2 第一节第 7 条与复核调整三、1：
 * 对仓库内全部格式合法的类型包（3 份样例、{@code TC-MODEL} 读入成功包、4 个静态检查用例组的设计包及附带 {@code finalized}）
 * 逐一存入再读出，并与参考实现生成的独立预期清单 {@code /lang/db-corpus-expected.tsv} 核对：
 * <ul>
 *   <li>收集到的编号集合与顺序同清单完全一致（不多不少）；</li>
 *   <li>预期 {@code OK} 的条目：读出再写出的包文本与存入前逐字相同；若带 {@code finalized}，读出再写出的 {@code finalized} 文本也与存入前逐字相同；</li>
 *   <li>预期 {@code REFERENCE_UNRESOLVED} 或 {@code STORAGE_CONFLICT} 的条目：精确报对应错误码。</li>
 * </ul>
 */
class JdbcTypeCatalogCorpusRoundtripTest {

    private static final String MANIFEST_RESOURCE = "/lang/db-corpus-expected.tsv";
    private static final List<String> SAMPLE_FILES = List.of("builtin.json", "samples.json", "goal.json");
    private static final List<String> CHECK_GROUPS = List.of("TC-S-STRUCT", "TC-S-ARG", "TC-S-EXPR", "TC-X");

    private record CorpusItem(
            String sourceId,
            TypePackage pkg,
            List<FinalizedEntrySpec> finalizedSpecs
    ) {
    }

    @Test
    void allFormatValidPackagesAcrossRepositoryMatchReferenceExpectedManifestAndRoundtripVerbatim() throws Exception {
        Map<String, String> expectedManifest = loadExpectedManifest();
        List<CorpusItem> collected = collectAllFormatValidCorpusItems();

        List<String> actualIds = collected.stream().map(CorpusItem::sourceId).toList();
        List<String> expectedIds = List.copyOf(expectedManifest.keySet());
        assertThat(actualIds)
                .as("Java 收集的格式合法语料编号集合与顺序必须与参考实现预期清单完全相同")
                .isEqualTo(expectedIds);

        int okCount = 0;
        int okWithFinalizedCount = 0;
        int refErrCount = 0;
        int conflictCount = 0;

        for (CorpusItem item : collected) {
            String expectedOutcome = expectedManifest.get(item.sourceId());
            if ("OK".equals(expectedOutcome)) {
                verifySuccessfulRoundtrip(item);
                okCount++;
                if (!item.finalizedSpecs().isEmpty()) {
                    okWithFinalizedCount++;
                }
            } else {
                DbStorageErrorCode expectedCode = DbStorageErrorCode.valueOf(expectedOutcome);
                verifyExpectedStorageRejection(item, expectedCode);
                if (expectedCode == DbStorageErrorCode.REFERENCE_UNRESOLVED) {
                    refErrCount++;
                } else {
                    conflictCount++;
                }
            }
        }

        assertThat(collected).isNotEmpty();
        assertThat(okCount + refErrCount + conflictCount).isEqualTo(collected.size());
        System.out.printf(
                "[JdbcTypeCatalogCorpusRoundtripTest] 语料比对完成：总计 %d 份，OK=%d（其中带 finalized=%d），"
                        + "REFERENCE_UNRESOLVED=%d，STORAGE_CONFLICT=%d%n",
                collected.size(), okCount, okWithFinalizedCount, refErrCount, conflictCount
        );
    }

    private static void verifySuccessfulRoundtrip(CorpusItem item) throws Exception {
        TypePackage pkg = item.pkg();
        String expectedPkgText = TypePackageWriter.write(pkg);

        if (pkg.packageKind() == PackageKind.BUILTIN) {
            try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(false)) {
                JdbcTypeCatalog catalog = new JdbcTypeCatalog(sandbox.dataSource());
                catalog.storeBuiltinPackage(pkg);
                TypePackage restoredPkg = catalog.readBuiltinPackage();
                assertThat(TypePackageWriter.write(restoredPkg))
                        .as(item.sourceId() + " 内置包存储往返文本应逐字一致")
                        .isEqualTo(expectedPkgText);
            }
            return;
        }

        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            JdbcTypeCatalog catalog = new JdbcTypeCatalog(sandbox.dataSource());
            List<Long> finalizedIds = List.of();
            long designId;

            try (Connection conn = sandbox.dataSource().getConnection()) {
                conn.setAutoCommit(false);
                try {
                    if (!item.finalizedSpecs().isEmpty()) {
                        finalizedIds = catalog.storeFinalizedEntries(
                                conn,
                                item.finalizedSpecs(),
                                pkg.languageVersion().format()
                        );
                    }
                    designId = catalog.storeDesignPackage(conn, pkg);
                    conn.commit();
                } catch (Throwable t) {
                    conn.rollback();
                    throw t;
                }
            }

            TypePackage restoredPkg = catalog.readDesignPackage(designId);
            assertThat(TypePackageWriter.write(restoredPkg))
                    .as(item.sourceId() + " 设计包存储往返文本应逐字一致")
                    .isEqualTo(expectedPkgText);

            if (!item.finalizedSpecs().isEmpty()) {
                String expectedFinText = FinalizedEntryWriter.writeEntries(item.finalizedSpecs());
                List<FinalizedEntrySpec> restoredFin = catalog.readFinalizedEntrySpecs(finalizedIds);
                assertThat(FinalizedEntryWriter.writeEntries(restoredFin))
                        .as(item.sourceId() + " 附带的 finalized 存储往返文本应逐字一致")
                        .isEqualTo(expectedFinText);
            }
        }
    }

    private static void verifyExpectedStorageRejection(CorpusItem item, DbStorageErrorCode expectedCode)
            throws Exception {
        TypePackage pkg = item.pkg();
        if (pkg.packageKind() == PackageKind.BUILTIN) {
            try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(false)) {
                JdbcTypeCatalog catalog = new JdbcTypeCatalog(sandbox.dataSource());
                assertThatThrownBy(() -> catalog.storeBuiltinPackage(pkg))
                        .as(item.sourceId() + " 应报 " + expectedCode)
                        .isInstanceOf(DbStorageException.class)
                        .extracting(ex -> ((DbStorageException) ex).code())
                        .isEqualTo(expectedCode);
            }
            return;
        }

        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            JdbcTypeCatalog catalog = new JdbcTypeCatalog(sandbox.dataSource());
            assertThatThrownBy(() -> catalog.storeFinalizedAndDesignPackage(item.finalizedSpecs(), pkg))
                    .as(item.sourceId() + " 应报 " + expectedCode)
                    .isInstanceOf(DbStorageException.class)
                    .extracting(ex -> ((DbStorageException) ex).code())
                    .isEqualTo(expectedCode);
        }
    }

    private static List<CorpusItem> collectAllFormatValidCorpusItems() throws Exception {
        List<CorpusItem> items = new ArrayList<>();

        // 1. 三份样例文件
        for (String sampleName : SAMPLE_FILES) {
            TypePackage pkg = TypePackageReader.read(SampleFiles.readSampleBytes(sampleName));
            items.add(new CorpusItem("sample:" + sampleName, pkg, List.of()));
        }

        // 2. TC-MODEL 中读入成功的包
        CaseGroupFile tcModel = readCaseGroup("/lang/TC-MODEL.json");
        for (CaseGroupFile.CaseItem c : tcModel.cases()) {
            if (!"model.roundtrip".equals(c.capability())) {
                continue;
            }
            CorpusItem parsed = tryParseCorpusInput(c.id(), c.input());
            if (parsed != null) {
                items.add(parsed);
            }
        }

        // 3. 四个静态检查用例组中格式合法的设计包（连同其 finalized）
        for (String group : CHECK_GROUPS) {
            CaseGroupFile file = readCaseGroup("/lang/" + group + ".json");
            for (CaseGroupFile.CaseItem c : file.cases()) {
                CorpusItem parsed = tryParseCorpusInput(c.id(), c.input());
                if (parsed != null) {
                    items.add(parsed);
                }
            }
        }

        return List.copyOf(items);
    }

    private static CorpusItem tryParseCorpusInput(String sourceId, JsonNode input) {
        if (input == null || !input.isObject()) {
            return null;
        }
        int srcCount = (input.has("sample") ? 1 : 0)
                + (input.has("package") ? 1 : 0)
                + (input.has("text") ? 1 : 0);
        if (srcCount != 1) {
            return null;
        }
        byte[] rawBytes;
        if (input.has("sample")) {
            JsonNode s = input.get("sample");
            if (s == null || !s.isTextual()) {
                return null;
            }
            rawBytes = SampleFiles.readSampleBytes(s.textValue());
        } else if (input.has("text")) {
            JsonNode t = input.get("text");
            if (t == null || !t.isTextual()) {
                return null;
            }
            rawBytes = t.textValue().getBytes(StandardCharsets.UTF_8);
        } else {
            JsonNode p = input.get("package");
            if (p == null || !p.isObject()) {
                return null;
            }
            rawBytes = CanonicalJsonPrinter.printJsonNode(p).getBytes(StandardCharsets.UTF_8);
        }

        TypePackage pkg;
        try {
            pkg = TypePackageReader.read(rawBytes);
        } catch (ModelFormatException ex) {
            return null;
        }

        if (pkg.packageKind() == PackageKind.BUILTIN && input.has("finalized")) {
            return null;
        }

        List<FinalizedEntrySpec> finalizedSpecs = List.of();
        if (input.has("finalized")) {
            JsonNode finNode = input.get("finalized");
            if (finNode == null || !finNode.isArray() || finNode.isEmpty()) {
                return null;
            }
            List<FinalizedEntrySpec> specs = new ArrayList<>(finNode.size());
            try {
                for (JsonNode elem : finNode) {
                    specs.add(FinalizedEntryReader.readEntry(CanonicalJsonPrinter.printJsonNode(elem), false));
                }
            } catch (ModelFormatException ex) {
                return null;
            }
            finalizedSpecs = List.copyOf(specs);
        }

        return new CorpusItem(sourceId, pkg, finalizedSpecs);
    }

    private static CaseGroupFile readCaseGroup(String resourcePath) throws Exception {
        try (InputStream in = JdbcTypeCatalogCorpusRoundtripTest.class.getResourceAsStream(resourcePath)) {
            assertThat(in).as("测试资源应存在: " + resourcePath).isNotNull();
            return CaseFileReader.read(in);
        }
    }

    private static Map<String, String> loadExpectedManifest() throws Exception {
        InputStream in = JdbcTypeCatalogCorpusRoundtripTest.class.getResourceAsStream(MANIFEST_RESOURCE);
        assertThat(in).as("预期清单资源应存在: " + MANIFEST_RESOURCE).isNotNull();
        Map<String, String> manifest = new LinkedHashMap<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                String[] parts = trimmed.split("\t");
                assertThat(parts).hasSize(2);
                String prev = manifest.put(parts[0], parts[1]);
                assertThat(prev).as("预期清单中存在重复编号: " + parts[0]).isNull();
            }
        }
        assertThat(manifest).isNotEmpty();
        return manifest;
    }
}
