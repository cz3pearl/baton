package me.mzj.baton.progress;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.cases.DefaultCapabilities;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实仓库构建进度与交付说明 T1–T4 全量核对测试（无 ui-smoke / mysql 标签，在常规 mvn test 中自动执行）。
 */
class RealRepositoryDeliveryTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    static Path locateRepositoryRoot() {
        Path found = findRepositoryRootUpward(Path.of("").toAbsolutePath().normalize());
        if (found == null) {
            found = findRepositoryRootUpward(SpringEndpointExtractor.locateProductClassesDir());
        }
        if (found == null) {
            throw new IllegalStateException("无法定位同时包含 docs/delivery 与 server/pom.xml 的仓库根目录");
        }
        try {
            Path repoRoot = found.toRealPath();
            Path expectedClassesDir = repoRoot.resolve("server/target/classes").toRealPath();
            Path actualClassesDir = SpringEndpointExtractor.locateProductClassesDir().toRealPath();
            assertThat(expectedClassesDir)
                    .as("仓库根目录下的 server/target/classes 应与当前运行产品编译目录一致")
                    .isEqualTo(actualClassesDir);
            return repoRoot;
        } catch (IOException ex) {
            throw new UncheckedIOException("规范化仓库根目录或产品编译目录真实路径失败", ex);
        }
    }

    @Test
    void realRepositoryPassesAllT1ToT4ChecksAndCoversCompletedSteps() {
        Path repoRoot = locateRepositoryRoot();
        Set<String> registeredCapabilities = DeliveryChecker.capabilityNamesOf(DefaultCapabilities.registry());
        assertThat(registeredCapabilities).isNotEmpty();

        List<ProgressIssue> issues = DeliveryRepositoryVerifier.verifyWithProductClassesDir(
                repoRoot,
                registeredCapabilities,
                RealRepositoryDeliveryTest.class.getClassLoader()
        );
        assertThat(issues)
                .withFailMessage(() -> "真实仓库 T1–T4 核对未通过（共 " + issues.size() + " 条问题）：\n"
                        + formatIssues(issues))
                .isEmpty();

        DeliveryChecker.CheckReport report = DeliveryChecker.check(repoRoot, registeredCapabilities);
        assertThat(report.isValid())
                .withFailMessage(() -> "真实仓库 R1–R8 核对未通过：\n" + formatIssues(report.issues()))
                .isTrue();
        assertThat(report.plan()).isNotNull();

        Set<String> completedStageKeys = Set.of("0", "1", "2", "3");
        List<String> stage0To3Steps = new ArrayList<>();
        for (ImplementationPlan.PlanStage stage : report.plan().stages()) {
            if (completedStageKeys.contains(stage.key())) {
                for (ImplementationPlan.PlanStep step : stage.steps()) {
                    stage0To3Steps.add(step.step());
                }
            }
        }
        assertThat(stage0To3Steps).hasSize(35);

        Set<String> expectedCompletedSteps = new LinkedHashSet<>(stage0To3Steps);
        expectedCompletedSteps.add("P.1a");
        expectedCompletedSteps.add("P.1b");
        assertThat(expectedCompletedSteps).hasSize(37);
        assertThat(report.validNotesByStep().keySet()).containsAll(expectedCompletedSteps);

        for (String stepId : expectedCompletedSteps) {
            DeliveryNote note = report.validNotesByStep().get(stepId);
            assertThat(note).as("步骤 %s 的有效交付说明", stepId).isNotNull();
            if ("1.9".equals(stepId)) {
                assertThat(note.mergedInto()).isEqualTo("1.4");
            } else {
                assertThat(note.mergedInto()).as("步骤 %s 的 merged_into", stepId).isNull();
            }
        }

        List<String> allClaimedGroups = new ArrayList<>();
        Set<String> uniqueClaimedGroups = new LinkedHashSet<>();
        Set<String> referencedCapabilities = new LinkedHashSet<>();
        for (DeliveryNote note : report.validNotesByStep().values()) {
            allClaimedGroups.addAll(note.caseGroups());
            uniqueClaimedGroups.addAll(note.caseGroups());
            for (DeliveryNote.Feature feature : note.features()) {
                if (feature.kind() == DeliveryNote.FeatureKind.CAPABILITY) {
                    referencedCapabilities.addAll(feature.capabilities());
                }
            }
        }

        assertThat(uniqueClaimedGroups)
                .isNotEmpty()
                .hasSize(allClaimedGroups.size());
        assertThat(referencedCapabilities)
                .containsExactlyInAnyOrderElementsOf(registeredCapabilities);
    }

    @Test
    void realRepositorySnapshotInTempDirDetectsSinglePointMutations(@TempDir Path tempRoot) throws IOException {
        Path repoRoot = locateRepositoryRoot();
        Set<String> registeredCapabilities = DeliveryChecker.capabilityNamesOf(DefaultCapabilities.registry());
        assertThat(registeredCapabilities).isNotEmpty();
        ClassLoader classLoader = RealRepositoryDeliveryTest.class.getClassLoader();

        // 1. 未篡改基线快照：返回 0 条问题
        Path baseDir = tempRoot.resolve("base-verify");
        copyRepositorySnapshot(repoRoot, baseDir, registeredCapabilities);
        List<ProgressIssue> baseIssues = DeliveryRepositoryVerifier.verifyWithProductClassesDir(
                baseDir, registeredCapabilities, classLoader
        );
        assertThat(baseIssues)
                .withFailMessage(() -> "未篡改快照 T1–T4 核对存在问题：\n" + formatIssues(baseIssues))
                .isEmpty();

        // 2. 仅删除 docs/delivery/3.2.json：3.0.json 的 F1.files 仍登记 TC-LINK.json，精确返回 1 条 R6（0 条 R8）
        Path mutMissing32Dir = tempRoot.resolve("mut-missing-3.2");
        copyRepositorySnapshot(repoRoot, mutMissing32Dir, registeredCapabilities);
        Files.delete(mutMissing32Dir.resolve("docs/delivery/3.2.json"));
        List<ProgressIssue> missing32Issues = DeliveryRepositoryVerifier.verifyWithProductClassesDir(
                mutMissing32Dir, registeredCapabilities, classLoader
        );
        assertThat(missing32Issues)
                .withFailMessage(() -> "仅删除 3.2.json 预期 1 条 R6，实际：\n" + formatIssues(missing32Issues))
                .hasSize(1);
        assertThat(missing32Issues.get(0).file()).isEqualTo("docs/delivery/");
        assertThat(missing32Issues.get(0).rule()).isEqualTo("R6");
        assertThat(missing32Issues.get(0).message()).contains("link.check");
        assertThat(missing32Issues).noneMatch(issue -> "R8".equals(issue.rule()));

        // 3. 删除 docs/delivery/3.2.json 并从 docs/delivery/3.0.json 的 F1.files 移除 TC-LINK.json：精确返回 R6 与 R8 共 2 条
        Path mutUnclaimedDir = tempRoot.resolve("mut-unclaimed-tc-link");
        copyRepositorySnapshot(repoRoot, mutUnclaimedDir, registeredCapabilities);
        Files.delete(mutUnclaimedDir.resolve("docs/delivery/3.2.json"));
        removeFileFromDocumentFeature(
                mutUnclaimedDir.resolve("docs/delivery/3.0.json"),
                "F1",
                "server/src/test/resources/lang/TC-LINK.json"
        );
        List<ProgressIssue> unclaimedIssues = DeliveryRepositoryVerifier.verifyWithProductClassesDir(
                mutUnclaimedDir, registeredCapabilities, classLoader
        );
        assertThat(unclaimedIssues)
                .withFailMessage(() -> "删除 3.2.json 并移除 3.0.json 中 TC-LINK.json 预期 2 条问题，实际：\n"
                        + formatIssues(unclaimedIssues))
                .hasSize(2);
        assertThat(unclaimedIssues.get(0).file()).isEqualTo("docs/delivery/");
        assertThat(unclaimedIssues.get(0).rule()).isEqualTo("R6");
        assertThat(unclaimedIssues.get(0).message()).contains("link.check");
        assertThat(unclaimedIssues.get(1).file()).isEqualTo("server/src/test/resources/lang/TC-LINK.json");
        assertThat(unclaimedIssues.get(1).rule()).isEqualTo("R8");
        assertThat(unclaimedIssues.get(1).message()).contains("TC-LINK");

        // 4. 仅将 docs/delivery/2.10.json 中 F2 的 page.tab 单点改为 "nonexistent-tab"：精确返回 1 条 T2
        Path mutBadTabDir = tempRoot.resolve("mut-bad-tab");
        copyRepositorySnapshot(repoRoot, mutBadTabDir, registeredCapabilities);
        replacePageFeatureTab(
                mutBadTabDir.resolve("docs/delivery/2.10.json"),
                "F2",
                "nonexistent-tab"
        );
        List<ProgressIssue> badTabIssues = DeliveryRepositoryVerifier.verifyWithProductClassesDir(
                mutBadTabDir, registeredCapabilities, classLoader
        );
        assertThat(badTabIssues)
                .withFailMessage(() -> "篡改 2.10.json F2 page.tab 预期 1 条 T2，实际：\n" + formatIssues(badTabIssues))
                .hasSize(1);
        assertThat(badTabIssues.get(0).file()).isEqualTo("docs/delivery/2.10.json");
        assertThat(badTabIssues.get(0).rule()).isEqualTo("T2");
        assertThat(badTabIssues.get(0).message()).contains("nonexistent-tab");
    }

    private static Path findRepositoryRootUpward(Path startDir) {
        Path current = startDir.toAbsolutePath().normalize();
        while (current != null) {
            if (Files.isDirectory(current.resolve("docs/delivery"))
                    && Files.isRegularFile(current.resolve("server/pom.xml"))) {
                return current;
            }
            current = current.getParent();
        }
        return null;
    }

    private static void copyRepositorySnapshot(
            Path repoRoot,
            Path snapshotDir,
            Set<String> registeredCapabilities
    ) throws IOException {
        Files.createDirectories(snapshotDir);

        // 1. 复制 docs/ 下唯一的 implementation-plan-v*.md
        List<Path> planFiles = new ArrayList<>();
        try (Stream<Path> docsStream = Files.list(repoRoot.resolve("docs"))) {
            docsStream.forEach(entry -> {
                String name = entry.getFileName().toString();
                if (name.startsWith("implementation-plan-v")
                        && name.endsWith(".md")
                        && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                    planFiles.add(entry);
                }
            });
        }
        assertThat(planFiles).as("docs/ 下唯一的 implementation-plan-v*.md").hasSize(1);
        copyRegularFile(planFiles.get(0), snapshotDir.resolve("docs").resolve(planFiles.get(0).getFileName()));

        // 2. 复制 docs/delivery/*.json
        Path srcDeliveryDir = repoRoot.resolve("docs/delivery");
        Path dstDeliveryDir = snapshotDir.resolve("docs/delivery");
        Files.createDirectories(dstDeliveryDir);
        try (Stream<Path> deliveryStream = Files.list(srcDeliveryDir)) {
            for (Path entry : deliveryStream.toList()) {
                String name = entry.getFileName().toString();
                if (name.endsWith(".json") && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                    copyRegularFile(entry, dstDeliveryDir.resolve(name));
                }
            }
        }

        // 3. 物化有效交付说明文档类功能 files 涉及的真实目录或普通文件
        DeliveryChecker.CheckReport sourceReport = DeliveryChecker.check(repoRoot, registeredCapabilities);
        assertThat(sourceReport.isValid())
                .withFailMessage(() -> "快照源仓库 R1–R8 必须通过：\n" + formatIssues(sourceReport.issues()))
                .isTrue();
        for (DeliveryNote note : sourceReport.validNotesByStep().values()) {
            for (DeliveryNote.Feature feature : note.features()) {
                if (feature.kind() == DeliveryNote.FeatureKind.DOCUMENT) {
                    for (String relPath : feature.files()) {
                        if (relPath.endsWith("/")) {
                            String stripped = relPath.substring(0, relPath.length() - 1);
                            Path srcDir = repoRoot.resolve(stripped);
                            assertThat(Files.isDirectory(srcDir, LinkOption.NOFOLLOW_LINKS)
                                    && !Files.isSymbolicLink(srcDir))
                                    .as("源目录应为真实目录: %s", relPath)
                                    .isTrue();
                            Files.createDirectories(snapshotDir.resolve(stripped));
                        } else {
                            Path srcFile = repoRoot.resolve(relPath);
                            copyRegularFile(srcFile, snapshotDir.resolve(relPath));
                        }
                    }
                }
            }
        }

        // 4. 复制 web/index.html 与 server/src/test/resources/lang/TC-*.json
        copyRegularFile(repoRoot.resolve("web/index.html"), snapshotDir.resolve("web/index.html"));
        Path srcCaseDir = repoRoot.resolve("server/src/test/resources/lang");
        Path dstCaseDir = snapshotDir.resolve("server/src/test/resources/lang");
        Files.createDirectories(dstCaseDir);
        try (Stream<Path> caseStream = Files.list(srcCaseDir)) {
            for (Path entry : caseStream.toList()) {
                String name = entry.getFileName().toString();
                if (name.startsWith("TC-")
                        && name.endsWith(".json")
                        && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                    copyRegularFile(entry, dstCaseDir.resolve(name));
                }
            }
        }

        // 5. 递归复制 server/target/classes 下的全部真实子目录与普通文件（绝不创建符号链接）
        copyDirectoryTreeWithoutSymlinks(
                repoRoot.resolve("server/target/classes"),
                snapshotDir.resolve("server/target/classes")
        );
    }

    private static void copyRegularFile(Path srcFile, Path dstFile) throws IOException {
        assertThat(Files.isRegularFile(srcFile, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(srcFile))
                .as("源文件应为非符号链接的普通文件: %s", srcFile)
                .isTrue();
        Files.createDirectories(dstFile.getParent());
        Files.copy(srcFile, dstFile, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void copyDirectoryTreeWithoutSymlinks(Path srcRoot, Path dstRoot) throws IOException {
        assertThat(Files.isDirectory(srcRoot, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(srcRoot))
                .as("源编译目录应为非符号链接的真实目录: %s", srcRoot)
                .isTrue();
        Files.walkFileTree(srcRoot, Set.of(), Integer.MAX_VALUE, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (attrs.isSymbolicLink() || Files.isSymbolicLink(dir)) {
                    throw new IllegalStateException("快照复制禁止符号链接目录: " + dir);
                }
                Files.createDirectories(dstRoot.resolve(srcRoot.relativize(dir)));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (attrs.isSymbolicLink() || Files.isSymbolicLink(file)) {
                    throw new IllegalStateException("快照复制禁止符号链接文件: " + file);
                }
                if (attrs.isRegularFile()) {
                    copyRegularFile(file, dstRoot.resolve(srcRoot.relativize(file)));
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void removeFileFromDocumentFeature(
            Path deliveryNotePath,
            String featureId,
            String targetFilePath
    ) throws IOException {
        ObjectNode root = (ObjectNode) MAPPER.readTree(
                Files.readString(deliveryNotePath, StandardCharsets.UTF_8)
        );
        ArrayNode features = (ArrayNode) root.get("features");
        boolean removed = false;
        for (JsonNode featureNode : features) {
            if (featureId.equals(featureNode.path("id").asText())) {
                ArrayNode files = (ArrayNode) featureNode.get("files");
                for (int i = 0; i < files.size(); i++) {
                    if (targetFilePath.equals(files.get(i).asText())) {
                        files.remove(i);
                        removed = true;
                        break;
                    }
                }
                break;
            }
        }
        assertThat(removed)
                .as("应从 %s 的 %s.files 中移除 %s", deliveryNotePath.getFileName(), featureId, targetFilePath)
                .isTrue();
        Files.writeString(
                deliveryNotePath,
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n",
                StandardCharsets.UTF_8
        );
    }

    private static void replacePageFeatureTab(
            Path deliveryNotePath,
            String featureId,
            String newTab
    ) throws IOException {
        ObjectNode root = (ObjectNode) MAPPER.readTree(
                Files.readString(deliveryNotePath, StandardCharsets.UTF_8)
        );
        ArrayNode features = (ArrayNode) root.get("features");
        boolean updated = false;
        for (JsonNode featureNode : features) {
            if (featureId.equals(featureNode.path("id").asText())) {
                ObjectNode pageNode = (ObjectNode) featureNode.get("page");
                assertThat(pageNode).isNotNull();
                pageNode.put("tab", newTab);
                updated = true;
                break;
            }
        }
        assertThat(updated)
                .as("应在 %s 中更新 %s.page.tab", deliveryNotePath.getFileName(), featureId)
                .isTrue();
        Files.writeString(
                deliveryNotePath,
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n",
                StandardCharsets.UTF_8
        );
    }

    private static String formatIssues(List<ProgressIssue> issues) {
        return issues.stream()
                .map(i -> "[" + i.rule() + "] " + i.file() + " -> " + i.message())
                .collect(Collectors.joining("\n"));
    }
}
