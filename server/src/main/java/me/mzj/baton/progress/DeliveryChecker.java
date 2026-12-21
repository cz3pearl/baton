package me.mzj.baton.progress;

import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.capability.RegisteredCapability;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 构建进度读取时核对器（覆盖 R1–R8）。
 */
public final class DeliveryChecker {

    private static final String DELIVERY_DIR_REL = "docs/delivery/";
    private static final String CASE_DIR_REL = "server/src/test/resources/lang/";
    private static final String CASE_DIR_NO_SLASH = "server/src/test/resources/lang";
    private static final String JSON_SUFFIX = ".json";
    private static final String CASE_PREFIX = "TC-";

    private DeliveryChecker() {
    }

    public record CheckReport(
            ImplementationPlan plan,
            Map<String, DeliveryNote> validNotesByStep,
            List<ProgressIssue> issues
    ) {
        public CheckReport {
            Objects.requireNonNull(validNotesByStep, "validNotesByStep");
            Objects.requireNonNull(issues, "issues");
            LinkedHashMap<String, DeliveryNote> copiedNotes = new LinkedHashMap<>();
            for (Map.Entry<String, DeliveryNote> entry : validNotesByStep.entrySet()) {
                Objects.requireNonNull(entry.getKey(), "step");
                Objects.requireNonNull(entry.getValue(), "note");
                copiedNotes.put(entry.getKey(), entry.getValue());
            }
            validNotesByStep = Collections.unmodifiableMap(copiedNotes);
            issues = List.copyOf(issues);
        }

        public boolean isValid() {
            return issues.isEmpty();
        }
    }

    public record VerifiedCaseRef(String group, CaseGroupFile.CaseItem item) {
        public VerifiedCaseRef {
            Objects.requireNonNull(group, "group");
            Objects.requireNonNull(item, "item");
        }
    }

    public record DetailedCheckReport(
            ImplementationPlan plan,
            Map<String, DeliveryNote> validNotesByStep,
            Map<String, CaseGroupFile> validCaseGroupsByName,
            Map<String, VerifiedCaseRef> unambiguousCasesById,
            List<ProgressIssue> issues
    ) {
        public DetailedCheckReport {
            Objects.requireNonNull(validNotesByStep, "validNotesByStep");
            Objects.requireNonNull(validCaseGroupsByName, "validCaseGroupsByName");
            Objects.requireNonNull(unambiguousCasesById, "unambiguousCasesById");
            Objects.requireNonNull(issues, "issues");

            LinkedHashMap<String, DeliveryNote> copiedNotes = new LinkedHashMap<>();
            for (Map.Entry<String, DeliveryNote> entry : validNotesByStep.entrySet()) {
                Objects.requireNonNull(entry.getKey(), "step");
                Objects.requireNonNull(entry.getValue(), "note");
                copiedNotes.put(entry.getKey(), entry.getValue());
            }
            validNotesByStep = Collections.unmodifiableMap(copiedNotes);

            LinkedHashMap<String, CaseGroupFile> copiedGroups = new LinkedHashMap<>();
            for (Map.Entry<String, CaseGroupFile> entry : validCaseGroupsByName.entrySet()) {
                Objects.requireNonNull(entry.getKey(), "group");
                Objects.requireNonNull(entry.getValue(), "groupFile");
                copiedGroups.put(entry.getKey(), entry.getValue());
            }
            validCaseGroupsByName = Collections.unmodifiableMap(copiedGroups);

            LinkedHashMap<String, VerifiedCaseRef> copiedCases = new LinkedHashMap<>();
            for (Map.Entry<String, VerifiedCaseRef> entry : unambiguousCasesById.entrySet()) {
                Objects.requireNonNull(entry.getKey(), "caseId");
                Objects.requireNonNull(entry.getValue(), "caseRef");
                copiedCases.put(entry.getKey(), entry.getValue());
            }
            unambiguousCasesById = Collections.unmodifiableMap(copiedCases);

            issues = List.copyOf(issues);
        }

        public boolean isValid() {
            return issues.isEmpty();
        }

        public CheckReport toCheckReport() {
            return new CheckReport(plan, validNotesByStep, issues);
        }
    }

    public static Set<String> capabilityNamesOf(CapabilityRegistry registry) {
        Objects.requireNonNull(registry, "registry");
        Set<String> names = new LinkedHashSet<>();
        for (RegisteredCapability cap : registry.all()) {
            names.add(cap.name());
        }
        return Collections.unmodifiableSet(names);
    }

    public static CheckReport check(Path repoRoot, Set<String> registeredCapabilities) {
        return checkDetailed(repoRoot, registeredCapabilities).toCheckReport();
    }

    public static DetailedCheckReport checkDetailed(Path repoRoot, Set<String> registeredCapabilities) {
        Objects.requireNonNull(repoRoot, "repoRoot");
        Objects.requireNonNull(registeredCapabilities, "registeredCapabilities");

        // 1. R1：docs/delivery/ 目录本身检查（不存在或不是目录时只报这一条，立即终止）
        Path deliveryDir = repoRoot.resolve("docs/delivery");
        if (!Files.exists(deliveryDir, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(deliveryDir)
                || !Files.isDirectory(deliveryDir, LinkOption.NOFOLLOW_LINKS)) {
            return new DetailedCheckReport(
                    null,
                    Map.of(),
                    Map.of(),
                    Map.of(),
                    List.of(new ProgressIssue(
                            DELIVERY_DIR_REL,
                            "R1",
                            "交付说明目录 docs/delivery/ 不存在或不是目录"
                    ))
            );
        }

        List<Path> deliveryEntries = new ArrayList<>();
        try (Stream<Path> stream = Files.list(deliveryDir)) {
            stream.forEach(deliveryEntries::add);
        } catch (IOException ex) {
            return new DetailedCheckReport(
                    null,
                    Map.of(),
                    Map.of(),
                    Map.of(),
                    List.of(new ProgressIssue(
                            DELIVERY_DIR_REL,
                            "R1",
                            "交付说明目录 docs/delivery/ 无法读取：" + ex.getMessage()
                    ))
            );
        }
        deliveryEntries.sort(Comparator.comparing(p -> p.getFileName().toString()));

        List<ProgressIssue> issues = new ArrayList<>();
        Map<String, DeliveryNote> validNotesByStep = new LinkedHashMap<>();
        boolean hasAnyJsonNoteR1Failure = false;
        Set<String> r1UnavailableSteps = new LinkedHashSet<>();

        // 2. R1：docs/delivery/ 顶层条目与各 *.json 文件检查
        for (Path entry : deliveryEntries) {
            String name = entry.getFileName().toString();
            if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                issues.add(new ProgressIssue(
                        DELIVERY_DIR_REL + name + "/",
                        "R1",
                        "docs/delivery/ 下不允许有子目录"
                ));
                continue;
            }
            boolean hasJsonStem = name.endsWith(JSON_SUFFIX) && name.length() > JSON_SUFFIX.length();
            if (!hasJsonStem) {
                issues.add(new ProgressIssue(
                        DELIVERY_DIR_REL + name,
                        "R1",
                        "docs/delivery/ 下只能有 *.json 普通文件"
                ));
                continue;
            }

            String stem = name.substring(0, name.length() - JSON_SUFFIX.length());
            String relFile = DELIVERY_DIR_REL + name;
            if (Files.isSymbolicLink(entry) || !Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                issues.add(new ProgressIssue(
                        relFile,
                        "R1",
                        "docs/delivery/ 下只能有 *.json 普通文件"
                ));
                hasAnyJsonNoteR1Failure = true;
                r1UnavailableSteps.add(stem);
                continue;
            }

            DeliveryNoteReader.NoteReadOutcome outcome = DeliveryNoteReader.read(entry, relFile, stem);
            if (outcome.issues().isEmpty()) {
                validNotesByStep.put(outcome.note().step(), outcome.note());
            } else {
                issues.addAll(outcome.issues());
                hasAnyJsonNoteR1Failure = true;
                r1UnavailableSteps.add(stem);
                if (outcome.rawTopLevelStep() != null) {
                    r1UnavailableSteps.add(outcome.rawTopLevelStep());
                }
            }
        }

        // 3. R2：计划读取、步骤存在性与 merged_into 检查（通过 R1 的文件 step 数学上必然两两互异，不保留无法触发的重复 step 分支）
        PlanReader.PlanReadResult planResult = PlanReader.read(repoRoot);
        ImplementationPlan plan = null;
        if (planResult instanceof PlanReader.PlanReadResult.Ok ok) {
            plan = ok.plan();
        } else if (planResult instanceof PlanReader.PlanReadResult.Failed failed) {
            issues.add(failed.issue());
        }

        for (DeliveryNote note : validNotesByStep.values()) {
            if (plan != null && !plan.stepsById().containsKey(note.step())) {
                issues.add(new ProgressIssue(
                        note.file(),
                        "R2",
                        "step \"" + note.step() + "\" 不在当前计划第四节表格中"
                ));
            }

            String target = note.mergedInto();
            if (target != null) {
                if (plan != null && !plan.stepsById().containsKey(target)) {
                    issues.add(new ProgressIssue(
                            note.file(),
                            "R2",
                            "merged_into 指向的步骤 \"" + target + "\" 在计划中不存在"
                    ));
                    continue;
                }
                if (r1UnavailableSteps.contains(target)) {
                    continue;
                }
                DeliveryNote targetNote = validNotesByStep.get(target);
                if (targetNote == null) {
                    issues.add(new ProgressIssue(
                            note.file(),
                            "R2",
                            "merged_into 指向的步骤 \"" + target + "\" 没有交付说明"
                    ));
                    continue;
                }
                if (targetNote.mergedInto() != null) {
                    issues.add(new ProgressIssue(
                            note.file(),
                            "R2",
                            "merged_into 指向的步骤 \"" + target + "\" 自身也带有 merged_into"
                    ));
                }
            }
        }

        // 4. R3：能力类功能引用的能力已注册
        Set<String> referencedCapabilities = new LinkedHashSet<>();
        for (DeliveryNote note : validNotesByStep.values()) {
            for (DeliveryNote.Feature feature : note.features()) {
                if (feature.kind() == DeliveryNote.FeatureKind.CAPABILITY) {
                    for (String cap : feature.capabilities()) {
                        referencedCapabilities.add(cap);
                        if (!registeredCapabilities.contains(cap)) {
                            issues.add(new ProgressIssue(
                                    note.file(),
                                    "R3",
                                    "功能 " + feature.id() + " 引用了未注册的能力：" + cap
                            ));
                        }
                    }
                }
            }
        }

        // 5. 用例目录扫描（R5 前置检查 + R4 跨文件/同文件用例编号唯一）
        CaseScanState caseScan = scanCaseDirectory(repoRoot, issues);

        // 6. R4：能力类试验用例核对
        if (!caseScan.caseDirMissingOrNotDir()) {
            for (DeliveryNote note : validNotesByStep.values()) {
                Set<String> noteCaseGroups = new LinkedHashSet<>(note.caseGroups());
                boolean noteHasBrokenCaseGroup = false;
                for (String g : noteCaseGroups) {
                    if (caseScan.brokenCaseGroups().contains(g)) {
                        noteHasBrokenCaseGroup = true;
                        break;
                    }
                }

                for (DeliveryNote.Feature feature : note.features()) {
                    if (feature.kind() != DeliveryNote.FeatureKind.CAPABILITY) {
                        continue;
                    }
                    Set<String> featureCaps = new LinkedHashSet<>(feature.capabilities());
                    for (DeliveryNote.Tryout tryout : feature.tryouts()) {
                        DeliveryNote.CapabilityTryout capTryout = (DeliveryNote.CapabilityTryout) tryout;
                        String caseId = capTryout.caseId();
                        if (caseScan.duplicateCaseIds().contains(caseId)) {
                            continue;
                        }
                        LoadedCaseInfo caseInfo = caseScan.unambiguousCasesById().get(caseId);
                        if (caseInfo == null) {
                            if (noteHasBrokenCaseGroup) {
                                continue;
                            }
                            issues.add(new ProgressIssue(
                                    note.file(),
                                    "R4",
                                    "功能 " + feature.id() + " 试验引用的用例不存在：" + caseId
                            ));
                            continue;
                        }
                        if (!featureCaps.contains(caseInfo.capability())) {
                            issues.add(new ProgressIssue(
                                    note.file(),
                                    "R4",
                                    "功能 " + feature.id() + " 试验用例 " + caseId + " 的能力 \""
                                            + caseInfo.capability() + "\" 不属于本功能的 capabilities"
                            ));
                        }
                        if (!noteCaseGroups.contains(caseInfo.group())) {
                            issues.add(new ProgressIssue(
                                    note.file(),
                                    "R4",
                                    "功能 " + feature.id() + " 试验用例 " + caseId + " 所属用例组 \""
                                            + caseInfo.group() + "\" 不属于本说明的 case_groups"
                            ));
                        }
                    }
                }
            }
        }

        // 7. R5：用例组存在性与至多被一份交付说明认领
        Map<String, List<String>> claimingStepsByGroup = new LinkedHashMap<>();
        for (DeliveryNote note : validNotesByStep.values()) {
            for (String group : note.caseGroups()) {
                claimingStepsByGroup.computeIfAbsent(group, k -> new ArrayList<>()).add(note.step());
                if (!caseScan.caseDirMissingOrNotDir()
                        && !caseScan.brokenCaseGroups().contains(group)
                        && !caseScan.validCaseGroups().contains(group)) {
                    issues.add(new ProgressIssue(
                            note.file(),
                            "R5",
                            "case_groups 中的用例组 \"" + group + "\" 在用例目录中不存在"
                    ));
                }
            }
        }
        for (Map.Entry<String, List<String>> entry : claimingStepsByGroup.entrySet()) {
            List<String> steps = entry.getValue();
            if (steps.size() > 1) {
                List<String> sortedSteps = new ArrayList<>(steps);
                sortedSteps.sort(String::compareTo);
                issues.add(new ProgressIssue(
                        DELIVERY_DIR_REL,
                        "R5",
                        "用例组 \"" + entry.getKey() + "\" 被多份交付说明重复认领：" + String.join("、", sortedSteps)
                ));
            }
        }

        // 8. R6：每个已注册能力至少出现在一份有效交付说明的能力类功能中
        if (!hasAnyJsonNoteR1Failure) {
            for (String regCap : registeredCapabilities) {
                if (!referencedCapabilities.contains(regCap)) {
                    issues.add(new ProgressIssue(
                            DELIVERY_DIR_REL,
                            "R6",
                            "已注册能力 \"" + regCap + "\" 未出现在任何交付说明的能力类功能中"
                    ));
                }
            }
        }

        // 9. R7：文档类功能 files 路径存在性与目录/普通文件类型匹配
        Set<String> documentedFiles = new LinkedHashSet<>();
        for (DeliveryNote note : validNotesByStep.values()) {
            for (DeliveryNote.Feature feature : note.features()) {
                if (feature.kind() != DeliveryNote.FeatureKind.DOCUMENT) {
                    continue;
                }
                for (String relPath : feature.files()) {
                    documentedFiles.add(relPath);
                    if (caseScan.caseDirMissingOrNotDir()
                            && (CASE_DIR_NO_SLASH.equals(relPath) || relPath.startsWith(CASE_DIR_REL))) {
                        continue;
                    }
                    checkDocumentPathR7(repoRoot, note.file(), feature.id(), relPath, issues);
                }
            }
        }

        // 10. R8：用例组完整（每个有效用例组要么被认领，要么精确用例文件出现在文档类 files 中）
        if (!caseScan.caseDirMissingOrNotDir() && !hasAnyJsonNoteR1Failure) {
            for (String group : caseScan.validCaseGroups()) {
                boolean claimed = claimingStepsByGroup.containsKey(group);
                String exactCaseFile = CASE_DIR_REL + group + JSON_SUFFIX;
                boolean listedInDoc = documentedFiles.contains(exactCaseFile);
                if (!claimed && !listedInDoc) {
                    issues.add(new ProgressIssue(
                            exactCaseFile,
                            "R8",
                            "用例组 \"" + group + "\" 既未被任何交付说明的 case_groups 认领，其用例文件也未出现在任何文档类功能的 files 中"
                    ));
                }
            }
        }

        issues.sort(ProgressIssue.COMPARATOR);
        return new DetailedCheckReport(
                plan,
                validNotesByStep,
                caseScan.validCaseGroupsByName(),
                caseScan.verifiedCasesById(),
                issues
        );
    }

    private static CaseScanState scanCaseDirectory(Path repoRoot, List<ProgressIssue> issues) {
        Path caseDir = repoRoot.resolve(CASE_DIR_NO_SLASH);
        if (!Files.exists(caseDir, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(caseDir)
                || !Files.isDirectory(caseDir, LinkOption.NOFOLLOW_LINKS)) {
            issues.add(new ProgressIssue(
                    CASE_DIR_REL,
                    "R5",
                    "用例目录 server/src/test/resources/lang/ 不存在或不是目录"
            ));
            return CaseScanState.missingDir();
        }

        List<Path> caseFiles = new ArrayList<>();
        try (Stream<Path> stream = Files.list(caseDir)) {
            stream.forEach(entry -> {
                Path fileNamePath = entry.getFileName();
                if (fileNamePath != null) {
                    String name = fileNamePath.toString();
                    if (name.startsWith(CASE_PREFIX)
                            && name.endsWith(JSON_SUFFIX)
                            && name.length() > (CASE_PREFIX.length() + JSON_SUFFIX.length())) {
                        caseFiles.add(entry);
                    }
                }
            });
        } catch (IOException ex) {
            issues.add(new ProgressIssue(
                    CASE_DIR_REL,
                    "R5",
                    "用例目录 server/src/test/resources/lang/ 不存在或不是目录"
            ));
            return CaseScanState.missingDir();
        }

        caseFiles.sort(Comparator.comparing(p -> p.getFileName().toString()));

        Set<String> validCaseGroups = new LinkedHashSet<>();
        Map<String, CaseGroupFile> validCaseGroupsByName = new LinkedHashMap<>();
        Set<String> brokenCaseGroups = new LinkedHashSet<>();
        Map<String, LoadedCaseInfo> unambiguousCasesById = new LinkedHashMap<>();
        Map<String, VerifiedCaseRef> verifiedCasesById = new LinkedHashMap<>();
        Map<String, String> firstSeenFileByCaseId = new LinkedHashMap<>();
        Set<String> duplicateCaseIds = new LinkedHashSet<>();

        for (Path casePath : caseFiles) {
            String fileName = casePath.getFileName().toString();
            String stem = fileName.substring(0, fileName.length() - JSON_SUFFIX.length());
            String relCaseFile = CASE_DIR_REL + fileName;

            if (Files.isSymbolicLink(casePath) || !Files.isRegularFile(casePath, LinkOption.NOFOLLOW_LINKS)) {
                brokenCaseGroups.add(stem);
                issues.add(new ProgressIssue(
                        relCaseFile,
                        "R5",
                        "用例文件读取失败或格式不合法：路径不是普通文件"
                ));
                continue;
            }

            CaseGroupFile groupFile;
            try {
                groupFile = CaseFileReader.read(casePath);
            } catch (IOException | RuntimeException ex) {
                brokenCaseGroups.add(stem);
                issues.add(new ProgressIssue(
                        relCaseFile,
                        "R5",
                        "用例文件读取失败或格式不合法：" + ex.getMessage()
                ));
                continue;
            }

            if (!stem.equals(groupFile.group())) {
                brokenCaseGroups.add(stem);
                issues.add(new ProgressIssue(
                        relCaseFile,
                        "R5",
                        "用例文件的 group 字段 \"" + groupFile.group() + "\" 与文件名 " + stem + ".json 不一致"
                ));
                continue;
            }

            validCaseGroups.add(stem);
            validCaseGroupsByName.put(stem, groupFile);
            for (CaseGroupFile.CaseItem item : groupFile.cases()) {
                String caseId = item.id();
                String prevFile = firstSeenFileByCaseId.putIfAbsent(caseId, relCaseFile);
                if (prevFile != null) {
                    duplicateCaseIds.add(caseId);
                    unambiguousCasesById.remove(caseId);
                    verifiedCasesById.remove(caseId);
                    issues.add(new ProgressIssue(
                            relCaseFile,
                            "R4",
                            "用例编号 " + caseId + " 重复（已在 " + prevFile + " 中出现）"
                    ));
                } else {
                    unambiguousCasesById.put(
                            caseId,
                            new LoadedCaseInfo(caseId, stem, item.capability(), relCaseFile)
                    );
                    verifiedCasesById.put(
                            caseId,
                            new VerifiedCaseRef(stem, item)
                    );
                }
            }
        }

        return new CaseScanState(
                false,
                validCaseGroups,
                validCaseGroupsByName,
                brokenCaseGroups,
                unambiguousCasesById,
                verifiedCasesById,
                duplicateCaseIds
        );
    }

    private static void checkDocumentPathR7(
            Path repoRoot,
            String noteFile,
            String featureId,
            String relPath,
            List<ProgressIssue> issues
    ) {
        // R7 同样按白名单检查父目录链不含符号链接，防止通过中间目录符号链接越界
        Path repoDirCheck = repoRoot;
        if (Files.isSymbolicLink(repoDirCheck) || !Files.isDirectory(repoDirCheck, LinkOption.NOFOLLOW_LINKS)) {
            issues.add(new ProgressIssue(
                    noteFile,
                    "R7",
                    "功能 " + featureId + " 的文件路径不存在：" + relPath
            ));
            return;
        }

        boolean expectDir = relPath.endsWith("/");
        String stripped = expectDir ? relPath.substring(0, relPath.length() - 1) : relPath;
        String[] segments = stripped.split("/", -1);
        Path cur = repoRoot;
        for (int i = 0; i < segments.length - 1; i++) {
            cur = cur.resolve(segments[i]);
            if (!Files.exists(cur, LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(cur)
                    || !Files.isDirectory(cur, LinkOption.NOFOLLOW_LINKS)) {
                issues.add(new ProgressIssue(
                        noteFile,
                        "R7",
                        "功能 " + featureId + " 的文件路径不存在：" + relPath
                ));
                return;
            }
        }

        Path target = cur.resolve(segments[segments.length - 1]);
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            issues.add(new ProgressIssue(
                    noteFile,
                    "R7",
                    "功能 " + featureId + " 的文件路径不存在：" + relPath
            ));
            return;
        }

        if (expectDir) {
            if (Files.isSymbolicLink(target) || !Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                issues.add(new ProgressIssue(
                        noteFile,
                        "R7",
                        "功能 " + featureId + " 的路径 \"" + relPath + "\" 以 / 结尾，但实际不是目录"
                ));
            }
        } else {
            if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                issues.add(new ProgressIssue(
                        noteFile,
                        "R7",
                        "功能 " + featureId + " 的路径 \"" + relPath + "\" 未以 / 结尾，但实际是目录"
                ));
            } else if (Files.isSymbolicLink(target) || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                issues.add(new ProgressIssue(
                        noteFile,
                        "R7",
                        "功能 " + featureId + " 的文件路径不是普通文件：" + relPath
                ));
            }
        }
    }

    private record LoadedCaseInfo(
            String caseId,
            String group,
            String capability,
            String relativeFile
    ) {
    }

    private record CaseScanState(
            boolean caseDirMissingOrNotDir,
            Set<String> validCaseGroups,
            Map<String, CaseGroupFile> validCaseGroupsByName,
            Set<String> brokenCaseGroups,
            Map<String, LoadedCaseInfo> unambiguousCasesById,
            Map<String, VerifiedCaseRef> verifiedCasesById,
            Set<String> duplicateCaseIds
    ) {
        static CaseScanState missingDir() {
            return new CaseScanState(true, Set.of(), Map.of(), Set.of(), Map.of(), Map.of(), Set.of());
        }
    }
}
