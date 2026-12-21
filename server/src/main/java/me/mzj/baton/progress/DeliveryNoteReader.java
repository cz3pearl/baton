package me.mzj.baton.progress;

import me.mzj.baton.lang.model.ModelFormatException;
import me.mzj.baton.lang.model.TypePackageReader;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 单份 baton-delivery/1 交付说明的严格读取与 R1 白名单校验器。
 */
public final class DeliveryNoteReader {

    public static final int MAX_BYTES = 262_144;
    public static final String EXPECTED_FORMAT = "baton-delivery/1";

    private static final Set<String> TOP_LEVEL_ALLOWED_KEYS = Set.of(
            "format", "step", "summary", "merged_into", "case_groups", "features", "not_included"
    );

    private static final Set<String> ALL_FEATURE_KEYS = Set.of(
            "id", "kind", "title", "description", "capabilities", "page", "endpoints", "files", "tryouts"
    );
    private static final Set<String> CAPABILITY_FEATURE_KEYS = Set.of(
            "id", "kind", "title", "description", "capabilities", "tryouts"
    );
    private static final Set<String> PAGE_FEATURE_KEYS = Set.of(
            "id", "kind", "title", "description", "page", "tryouts"
    );
    private static final Set<String> API_FEATURE_KEYS = Set.of(
            "id", "kind", "title", "description", "endpoints", "tryouts"
    );
    private static final Set<String> DOCUMENT_FEATURE_KEYS = Set.of(
            "id", "kind", "title", "description", "files"
    );

    private static final Set<String> PAGE_LOCATION_KEYS = Set.of("tab", "location");
    private static final Set<String> CAPABILITY_TRYOUT_KEYS = Set.of("case", "look_for");
    private static final Set<String> PAGE_TRYOUT_KEYS = Set.of("steps", "look_for", "test");
    private static final Set<String> API_TRYOUT_KEYS = Set.of("test", "look_for");

    private static final Set<String> ALLOWED_HTTP_METHODS = Set.of(
            "GET", "POST", "PUT", "DELETE", "PATCH"
    );

    private static final int SUMMARY_MAX_LEN = 100;
    private static final int NOT_INCLUDED_MAX_LEN = 100;
    private static final int FEATURE_TITLE_MAX_LEN = 30;
    private static final int FEATURE_DESC_MAX_LEN = 300;
    private static final int PAGE_LOCATION_MAX_LEN = 60;
    private static final int STEP_MAX_LEN = 80;
    private static final int LOOK_FOR_MAX_LEN = 200;

    private static final int MIN_TRYOUTS = 1;
    private static final int MAX_TRYOUTS = 5;
    private static final int MIN_STEPS = 1;
    private static final int MAX_STEPS = 8;

    private DeliveryNoteReader() {
    }

    public record NoteReadOutcome(
            DeliveryNote note,
            String rawTopLevelStep,
            List<ProgressIssue> issues
    ) {
        public NoteReadOutcome {
            Objects.requireNonNull(issues, "issues");
            issues = List.copyOf(issues);
            if (issues.isEmpty() && note == null) {
                throw new IllegalArgumentException("无 R1 问题时 note 不能为空");
            }
            if (!issues.isEmpty() && note != null) {
                throw new IllegalArgumentException("存在 R1 问题时 note 必须为 null");
            }
        }
    }

    public static NoteReadOutcome read(Path file, String relativeFilePath, String expectedStepFromFileName) {
        Objects.requireNonNull(file, "file");
        Objects.requireNonNull(relativeFilePath, "relativeFilePath");
        Objects.requireNonNull(expectedStepFromFileName, "expectedStepFromFileName");

        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return singleFailure(relativeFilePath, null, "docs/delivery/ 下只能有 *.json 普通文件");
        }

        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file);
        } catch (IOException ex) {
            return singleFailure(relativeFilePath, null, "交付说明文件读取失败：" + ex.getMessage());
        }

        if (bytes.length > MAX_BYTES) {
            return singleFailure(
                    relativeFilePath,
                    null,
                    "文件大小 " + bytes.length + " 字节超过上限 " + MAX_BYTES + " 字节"
            );
        }

        if (hasBom(bytes)) {
            return singleFailure(relativeFilePath, null, "文件不得包含 BOM");
        }

        String decoded;
        try {
            decoded = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException ex) {
            return singleFailure(relativeFilePath, null, "文件不是合法的 UTF-8 文本");
        }

        TypePackageReader.RawJsonValue rootValue;
        try {
            rootValue = TypePackageReader.parseStrictJson(decoded);
        } catch (ModelFormatException ex) {
            return singleFailure(relativeFilePath, null, "不是合法的严格 JSON：" + ex.getMessage());
        }

        if (!(rootValue instanceof TypePackageReader.RawObject rootObj)) {
            return singleFailure(relativeFilePath, null, "顶层必须是 JSON 对象");
        }

        String rawTopLevelStep = null;
        TypePackageReader.RawJsonValue rawStepNode = rootObj.get("step");
        if (rawStepNode instanceof TypePackageReader.RawString rawStepStr && !rawStepStr.value().isBlank()) {
            rawTopLevelStep = rawStepStr.value();
        }

        List<ProgressIssue> issues = new ArrayList<>();
        for (String key : rootObj.fields().keySet()) {
            if (!TOP_LEVEL_ALLOWED_KEYS.contains(key)) {
                issues.add(r1(relativeFilePath, "顶层 包含不允许的字段：" + key));
            }
        }

        // format 串行检查，失败立即短路本文件其余全部顶层及下层检查
        if (!rootObj.has("format")) {
            issues.add(r1(relativeFilePath, "顶层 缺少必填字段：format"));
            return finishFailure(rawTopLevelStep, issues);
        }
        TypePackageReader.RawJsonValue formatNode = rootObj.get("format");
        if (!(formatNode instanceof TypePackageReader.RawString formatStr)) {
            issues.add(r1(relativeFilePath, "format 类型错误，期望字符串"));
            return finishFailure(rawTopLevelStep, issues);
        }
        if (!EXPECTED_FORMAT.equals(formatStr.value())) {
            issues.add(r1(
                    relativeFilePath,
                    "format 必须为 \"" + EXPECTED_FORMAT + "\"，实际为 \"" + formatStr.value() + "\""
            ));
            return finishFailure(rawTopLevelStep, issues);
        }

        // step
        String step = null;
        if (!rootObj.has("step")) {
            issues.add(r1(relativeFilePath, "顶层 缺少必填字段：step"));
        } else if (!(rootObj.get("step") instanceof TypePackageReader.RawString stepStr)) {
            issues.add(r1(relativeFilePath, "step 类型错误，期望字符串"));
        } else if (stepStr.value().isBlank()) {
            issues.add(r1(relativeFilePath, "step 不能为空白字符串"));
        } else {
            step = stepStr.value();
            if (!expectedStepFromFileName.equals(step)) {
                issues.add(r1(
                        relativeFilePath,
                        "文件名 " + expectedStepFromFileName + ".json 与 step 字段 \"" + step + "\" 不一致"
                ));
            }
        }

        // summary
        String summary = validateRequiredString(
                relativeFilePath, rootObj, "顶层", "summary", SUMMARY_MAX_LEN, issues
        );

        // merged_into（可选）
        boolean hasMergedIntoKey = rootObj.has("merged_into");
        boolean hasValidMergedInto = false;
        String mergedInto = null;
        if (hasMergedIntoKey) {
            TypePackageReader.RawJsonValue mergedNode = rootObj.get("merged_into");
            if (!(mergedNode instanceof TypePackageReader.RawString mergedStr)) {
                issues.add(r1(relativeFilePath, "merged_into 类型错误，期望字符串"));
            } else if (mergedStr.value().isBlank()) {
                issues.add(r1(relativeFilePath, "merged_into 不能为空白字符串"));
            } else {
                hasValidMergedInto = true;
                mergedInto = mergedStr.value();
            }
        }

        // case_groups
        List<String> caseGroups = new ArrayList<>();
        if (!rootObj.has("case_groups")) {
            issues.add(r1(relativeFilePath, "顶层 缺少必填字段：case_groups"));
        } else if (!(rootObj.get("case_groups") instanceof TypePackageReader.RawArray cgArr)) {
            issues.add(r1(relativeFilePath, "case_groups 类型错误，期望数组"));
        } else if (hasValidMergedInto && !cgArr.elements().isEmpty()) {
            issues.add(r1(relativeFilePath, "带 merged_into 时 case_groups 必须为空数组"));
        } else {
            Set<String> seenGroups = new LinkedHashSet<>();
            for (int i = 0; i < cgArr.elements().size(); i++) {
                String itemLoc = "case_groups[" + i + "]";
                TypePackageReader.RawJsonValue elem = cgArr.elements().get(i);
                if (!(elem instanceof TypePackageReader.RawString s)) {
                    issues.add(r1(relativeFilePath, itemLoc + " 类型错误，期望字符串"));
                } else if (s.value().isBlank()) {
                    issues.add(r1(relativeFilePath, itemLoc + " 不能为空白字符串"));
                } else if (!seenGroups.add(s.value())) {
                    issues.add(r1(relativeFilePath, "case_groups 包含重复项 \"" + s.value() + "\""));
                } else {
                    caseGroups.add(s.value());
                }
            }
        }

        // features
        List<DeliveryNote.Feature> features = new ArrayList<>();
        if (!rootObj.has("features")) {
            issues.add(r1(relativeFilePath, "顶层 缺少必填字段：features"));
        } else if (!(rootObj.get("features") instanceof TypePackageReader.RawArray featArr)) {
            issues.add(r1(relativeFilePath, "features 类型错误，期望数组"));
        } else if (hasValidMergedInto) {
            if (!featArr.elements().isEmpty()) {
                issues.add(r1(relativeFilePath, "带 merged_into 时 features 必须为空数组"));
            }
        } else {
            if (!hasMergedIntoKey && featArr.elements().isEmpty()) {
                issues.add(r1(relativeFilePath, "未带 merged_into 时 features 至少包含 1 项"));
            }
            for (int i = 0; i < featArr.elements().size(); i++) {
                DeliveryNote.Feature feature = validateFeature(
                        relativeFilePath, featArr.elements().get(i), i, issues
                );
                if (feature != null) {
                    features.add(feature);
                }
            }
        }

        // not_included
        List<String> notIncluded = new ArrayList<>();
        if (!rootObj.has("not_included")) {
            issues.add(r1(relativeFilePath, "顶层 缺少必填字段：not_included"));
        } else if (!(rootObj.get("not_included") instanceof TypePackageReader.RawArray niArr)) {
            issues.add(r1(relativeFilePath, "not_included 类型错误，期望数组"));
        } else {
            for (int i = 0; i < niArr.elements().size(); i++) {
                String itemLoc = "not_included[" + i + "]";
                TypePackageReader.RawJsonValue elem = niArr.elements().get(i);
                if (!(elem instanceof TypePackageReader.RawString s)) {
                    issues.add(r1(relativeFilePath, itemLoc + " 类型错误，期望字符串"));
                } else if (s.value().isBlank()) {
                    issues.add(r1(relativeFilePath, itemLoc + " 不能为空白字符串"));
                } else {
                    int cpLen = codePointLength(s.value());
                    if (cpLen > NOT_INCLUDED_MAX_LEN) {
                        issues.add(r1(
                                relativeFilePath,
                                itemLoc + " 超过 " + NOT_INCLUDED_MAX_LEN + " 字上限（实际 " + cpLen + " 字）"
                        ));
                    } else {
                        notIncluded.add(s.value());
                    }
                }
            }
        }

        if (!issues.isEmpty()) {
            return finishFailure(rawTopLevelStep, issues);
        }

        DeliveryNote note = new DeliveryNote(
                relativeFilePath,
                EXPECTED_FORMAT,
                step,
                summary,
                mergedInto,
                caseGroups,
                features,
                notIncluded
        );
        return new NoteReadOutcome(note, rawTopLevelStep, List.of());
    }

    private static DeliveryNote.Feature validateFeature(
            String relativeFilePath,
            TypePackageReader.RawJsonValue featElem,
            int index,
            List<ProgressIssue> issues
    ) {
        String featLoc = "features[" + index + "]";
        if (!(featElem instanceof TypePackageReader.RawObject featObj)) {
            issues.add(r1(relativeFilePath, featLoc + " 类型错误，期望对象"));
            return null;
        }

        int issuesBefore = issues.size();

        DeliveryNote.FeatureKind kind = null;
        ProgressIssue kindIssue = null;
        if (!featObj.has("kind")) {
            kindIssue = r1(relativeFilePath, featLoc + " 缺少必填字段：kind");
        } else if (!(featObj.get("kind") instanceof TypePackageReader.RawString kindStr)) {
            kindIssue = r1(relativeFilePath, featLoc + ".kind 类型错误，期望字符串");
        } else if (kindStr.value().isBlank()) {
            kindIssue = r1(relativeFilePath, featLoc + ".kind 不能为空白字符串");
        } else {
            kind = switch (kindStr.value()) {
                case "capability" -> DeliveryNote.FeatureKind.CAPABILITY;
                case "page" -> DeliveryNote.FeatureKind.PAGE;
                case "api" -> DeliveryNote.FeatureKind.API;
                case "document" -> DeliveryNote.FeatureKind.DOCUMENT;
                default -> null;
            };
            if (kind == null) {
                kindIssue = r1(
                        relativeFilePath,
                        featLoc + ".kind 取值不合法：\"" + kindStr.value()
                                + "\"（允许值：capability、page、api、document）"
                );
            }
        }

        Set<String> allowedKeys = allowedFeatureKeysFor(kind);
        for (String key : featObj.fields().keySet()) {
            if (!allowedKeys.contains(key)) {
                issues.add(r1(relativeFilePath, featLoc + " 包含不允许的字段：" + key));
            }
        }

        // id
        String expectedId = "F" + (index + 1);
        String id = null;
        if (!featObj.has("id")) {
            issues.add(r1(relativeFilePath, featLoc + " 缺少必填字段：id"));
        } else if (!(featObj.get("id") instanceof TypePackageReader.RawString idStr)) {
            issues.add(r1(relativeFilePath, featLoc + ".id 类型错误，期望字符串"));
        } else if (idStr.value().isBlank()) {
            issues.add(r1(relativeFilePath, featLoc + ".id 不能为空白字符串"));
        } else if (!expectedId.equals(idStr.value())) {
            issues.add(r1(
                    relativeFilePath,
                    featLoc + ".id 必须为 \"" + expectedId + "\"，实际为 \"" + idStr.value() + "\""
            ));
        } else {
            id = idStr.value();
        }

        // kind
        if (kindIssue != null) {
            issues.add(kindIssue);
        }

        // title & description
        String title = validateRequiredString(
                relativeFilePath, featObj, featLoc, "title", FEATURE_TITLE_MAX_LEN, issues
        );
        String description = validateRequiredString(
                relativeFilePath, featObj, featLoc, "description", FEATURE_DESC_MAX_LEN, issues
        );

        // kind 不合法时短路类别专属字段与 tryouts
        if (kind == null) {
            return null;
        }

        List<String> capabilities = List.of();
        DeliveryNote.PageLocation pageLocation = null;
        List<String> endpoints = List.of();
        List<String> files = List.of();
        List<DeliveryNote.Tryout> tryouts = List.of();

        switch (kind) {
            case CAPABILITY -> {
                capabilities = validateCapabilitiesArray(relativeFilePath, featObj, featLoc, issues);
                tryouts = validateTryoutsArray(relativeFilePath, featObj, featLoc, kind, issues);
            }
            case PAGE -> {
                pageLocation = validatePageLocation(relativeFilePath, featObj, featLoc, issues);
                tryouts = validateTryoutsArray(relativeFilePath, featObj, featLoc, kind, issues);
            }
            case API -> {
                endpoints = validateEndpointsArray(relativeFilePath, featObj, featLoc, issues);
                tryouts = validateTryoutsArray(relativeFilePath, featObj, featLoc, kind, issues);
            }
            case DOCUMENT -> {
                files = validateFilesArray(relativeFilePath, featObj, featLoc, issues);
            }
        }

        if (issues.size() != issuesBefore) {
            return null;
        }
        return new DeliveryNote.Feature(
                id, kind, title, description, capabilities, pageLocation, endpoints, files, tryouts
        );
    }

    private static Set<String> allowedFeatureKeysFor(DeliveryNote.FeatureKind kind) {
        if (kind == null) {
            return ALL_FEATURE_KEYS;
        }
        return switch (kind) {
            case CAPABILITY -> CAPABILITY_FEATURE_KEYS;
            case PAGE -> PAGE_FEATURE_KEYS;
            case API -> API_FEATURE_KEYS;
            case DOCUMENT -> DOCUMENT_FEATURE_KEYS;
        };
    }

    private static List<String> validateCapabilitiesArray(
            String relativeFilePath,
            TypePackageReader.RawObject featObj,
            String featLoc,
            List<ProgressIssue> issues
    ) {
        if (!featObj.has("capabilities")) {
            issues.add(r1(relativeFilePath, featLoc + " 缺少必填字段：capabilities"));
            return List.of();
        }
        if (!(featObj.get("capabilities") instanceof TypePackageReader.RawArray arr)) {
            issues.add(r1(relativeFilePath, featLoc + ".capabilities 类型错误，期望数组"));
            return List.of();
        }
        if (arr.elements().isEmpty()) {
            issues.add(r1(relativeFilePath, featLoc + ".capabilities 不能为空数组"));
            return List.of();
        }
        List<String> result = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < arr.elements().size(); i++) {
            String itemLoc = featLoc + ".capabilities[" + i + "]";
            TypePackageReader.RawJsonValue elem = arr.elements().get(i);
            if (!(elem instanceof TypePackageReader.RawString s)) {
                issues.add(r1(relativeFilePath, itemLoc + " 类型错误，期望字符串"));
            } else if (s.value().isBlank()) {
                issues.add(r1(relativeFilePath, itemLoc + " 不能为空白字符串"));
            } else if (!seen.add(s.value())) {
                issues.add(r1(relativeFilePath, featLoc + ".capabilities 包含重复项 \"" + s.value() + "\""));
            } else {
                result.add(s.value());
            }
        }
        return result;
    }

    private static DeliveryNote.PageLocation validatePageLocation(
            String relativeFilePath,
            TypePackageReader.RawObject featObj,
            String featLoc,
            List<ProgressIssue> issues
    ) {
        if (!featObj.has("page")) {
            issues.add(r1(relativeFilePath, featLoc + " 缺少必填字段：page"));
            return null;
        }
        String pageLoc = featLoc + ".page";
        if (!(featObj.get("page") instanceof TypePackageReader.RawObject pageObj)) {
            issues.add(r1(relativeFilePath, pageLoc + " 类型错误，期望对象"));
            return null;
        }
        int before = issues.size();
        for (String key : pageObj.fields().keySet()) {
            if (!PAGE_LOCATION_KEYS.contains(key)) {
                issues.add(r1(relativeFilePath, pageLoc + " 包含不允许的字段：" + key));
            }
        }
        String tab = validateRequiredString(relativeFilePath, pageObj, pageLoc, "tab", -1, issues);
        String location = validateRequiredString(
                relativeFilePath, pageObj, pageLoc, "location", PAGE_LOCATION_MAX_LEN, issues
        );
        if (issues.size() != before) {
            return null;
        }
        return new DeliveryNote.PageLocation(tab, location);
    }

    private static List<String> validateEndpointsArray(
            String relativeFilePath,
            TypePackageReader.RawObject featObj,
            String featLoc,
            List<ProgressIssue> issues
    ) {
        if (!featObj.has("endpoints")) {
            issues.add(r1(relativeFilePath, featLoc + " 缺少必填字段：endpoints"));
            return List.of();
        }
        if (!(featObj.get("endpoints") instanceof TypePackageReader.RawArray arr)) {
            issues.add(r1(relativeFilePath, featLoc + ".endpoints 类型错误，期望数组"));
            return List.of();
        }
        if (arr.elements().isEmpty()) {
            issues.add(r1(relativeFilePath, featLoc + ".endpoints 不能为空数组"));
            return List.of();
        }
        List<String> result = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < arr.elements().size(); i++) {
            String itemLoc = featLoc + ".endpoints[" + i + "]";
            TypePackageReader.RawJsonValue elem = arr.elements().get(i);
            if (!(elem instanceof TypePackageReader.RawString s)) {
                issues.add(r1(relativeFilePath, itemLoc + " 类型错误，期望字符串"));
            } else if (s.value().isBlank()) {
                issues.add(r1(relativeFilePath, itemLoc + " 不能为空白字符串"));
            } else {
                String formatError = validateEndpointFormat(itemLoc, s.value());
                if (formatError != null) {
                    issues.add(r1(relativeFilePath, formatError));
                } else if (!seen.add(s.value())) {
                    issues.add(r1(relativeFilePath, featLoc + ".endpoints 包含重复项 \"" + s.value() + "\""));
                } else {
                    result.add(s.value());
                }
            }
        }
        return result;
    }

    private static List<String> validateFilesArray(
            String relativeFilePath,
            TypePackageReader.RawObject featObj,
            String featLoc,
            List<ProgressIssue> issues
    ) {
        if (!featObj.has("files")) {
            issues.add(r1(relativeFilePath, featLoc + " 缺少必填字段：files"));
            return List.of();
        }
        if (!(featObj.get("files") instanceof TypePackageReader.RawArray arr)) {
            issues.add(r1(relativeFilePath, featLoc + ".files 类型错误，期望数组"));
            return List.of();
        }
        if (arr.elements().isEmpty()) {
            issues.add(r1(relativeFilePath, featLoc + ".files 不能为空数组"));
            return List.of();
        }
        List<String> result = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < arr.elements().size(); i++) {
            String itemLoc = featLoc + ".files[" + i + "]";
            TypePackageReader.RawJsonValue elem = arr.elements().get(i);
            if (!(elem instanceof TypePackageReader.RawString s)) {
                issues.add(r1(relativeFilePath, itemLoc + " 类型错误，期望字符串"));
            } else if (s.value().isBlank()) {
                issues.add(r1(relativeFilePath, itemLoc + " 不能为空白字符串"));
            } else {
                String pathError = validateRepoRelativePath(itemLoc, s.value());
                if (pathError != null) {
                    issues.add(r1(relativeFilePath, pathError));
                } else if (!seen.add(s.value())) {
                    issues.add(r1(relativeFilePath, featLoc + ".files 包含重复项 \"" + s.value() + "\""));
                } else {
                    result.add(s.value());
                }
            }
        }
        return result;
    }

    private static List<DeliveryNote.Tryout> validateTryoutsArray(
            String relativeFilePath,
            TypePackageReader.RawObject featObj,
            String featLoc,
            DeliveryNote.FeatureKind kind,
            List<ProgressIssue> issues
    ) {
        if (!featObj.has("tryouts")) {
            issues.add(r1(relativeFilePath, featLoc + " 缺少必填字段：tryouts"));
            return List.of();
        }
        if (!(featObj.get("tryouts") instanceof TypePackageReader.RawArray tryArr)) {
            issues.add(r1(relativeFilePath, featLoc + ".tryouts 类型错误，期望数组"));
            return List.of();
        }
        int count = tryArr.elements().size();
        if (count < MIN_TRYOUTS || count > MAX_TRYOUTS) {
            issues.add(r1(
                    relativeFilePath,
                    featLoc + ".tryouts 条数必须在 " + MIN_TRYOUTS + "–" + MAX_TRYOUTS + " 之间，实际为 " + count
            ));
        }

        List<DeliveryNote.Tryout> result = new ArrayList<>();
        for (int j = 0; j < count; j++) {
            String tryLoc = featLoc + ".tryouts[" + j + "]";
            TypePackageReader.RawJsonValue elem = tryArr.elements().get(j);
            if (!(elem instanceof TypePackageReader.RawObject tryObj)) {
                issues.add(r1(relativeFilePath, tryLoc + " 类型错误，期望对象"));
                continue;
            }
            DeliveryNote.Tryout tryout = switch (kind) {
                case CAPABILITY -> validateCapabilityTryout(relativeFilePath, tryObj, tryLoc, issues);
                case PAGE -> validatePageTryout(relativeFilePath, tryObj, tryLoc, issues);
                case API -> validateApiTryout(relativeFilePath, tryObj, tryLoc, issues);
                case DOCUMENT -> null;
            };
            if (tryout != null) {
                result.add(tryout);
            }
        }
        return result;
    }

    private static DeliveryNote.CapabilityTryout validateCapabilityTryout(
            String relativeFilePath,
            TypePackageReader.RawObject tryObj,
            String tryLoc,
            List<ProgressIssue> issues
    ) {
        int before = issues.size();
        for (String key : tryObj.fields().keySet()) {
            if (!CAPABILITY_TRYOUT_KEYS.contains(key)) {
                issues.add(r1(relativeFilePath, tryLoc + " 包含不允许的字段：" + key));
            }
        }
        String caseId = validateRequiredString(relativeFilePath, tryObj, tryLoc, "case", -1, issues);
        String lookFor = validateRequiredString(
                relativeFilePath, tryObj, tryLoc, "look_for", LOOK_FOR_MAX_LEN, issues
        );
        if (issues.size() != before) {
            return null;
        }
        return new DeliveryNote.CapabilityTryout(caseId, lookFor);
    }

    private static DeliveryNote.PageTryout validatePageTryout(
            String relativeFilePath,
            TypePackageReader.RawObject tryObj,
            String tryLoc,
            List<ProgressIssue> issues
    ) {
        int before = issues.size();
        for (String key : tryObj.fields().keySet()) {
            if (!PAGE_TRYOUT_KEYS.contains(key)) {
                issues.add(r1(relativeFilePath, tryLoc + " 包含不允许的字段：" + key));
            }
        }

        List<String> steps = new ArrayList<>();
        if (!tryObj.has("steps")) {
            issues.add(r1(relativeFilePath, tryLoc + " 缺少必填字段：steps"));
        } else if (!(tryObj.get("steps") instanceof TypePackageReader.RawArray stepsArr)) {
            issues.add(r1(relativeFilePath, tryLoc + ".steps 类型错误，期望数组"));
        } else {
            int stepCount = stepsArr.elements().size();
            if (stepCount < MIN_STEPS || stepCount > MAX_STEPS) {
                issues.add(r1(
                        relativeFilePath,
                        tryLoc + ".steps 条数必须在 " + MIN_STEPS + "–" + MAX_STEPS + " 之间，实际为 " + stepCount
                ));
            }
            for (int k = 0; k < stepCount; k++) {
                String stepLoc = tryLoc + ".steps[" + k + "]";
                TypePackageReader.RawJsonValue stepElem = stepsArr.elements().get(k);
                if (!(stepElem instanceof TypePackageReader.RawString s)) {
                    issues.add(r1(relativeFilePath, stepLoc + " 类型错误，期望字符串"));
                } else if (s.value().isBlank()) {
                    issues.add(r1(relativeFilePath, stepLoc + " 不能为空白字符串"));
                } else {
                    int cpLen = codePointLength(s.value());
                    if (cpLen > STEP_MAX_LEN) {
                        issues.add(r1(
                                relativeFilePath,
                                stepLoc + " 超过 " + STEP_MAX_LEN + " 字上限（实际 " + cpLen + " 字）"
                        ));
                    } else {
                        steps.add(s.value());
                    }
                }
            }
        }

        String lookFor = validateRequiredString(
                relativeFilePath, tryObj, tryLoc, "look_for", LOOK_FOR_MAX_LEN, issues
        );
        String testRef = validateRequiredTestRef(relativeFilePath, tryObj, tryLoc, issues);

        if (issues.size() != before) {
            return null;
        }
        return new DeliveryNote.PageTryout(steps, lookFor, testRef);
    }

    private static DeliveryNote.ApiTryout validateApiTryout(
            String relativeFilePath,
            TypePackageReader.RawObject tryObj,
            String tryLoc,
            List<ProgressIssue> issues
    ) {
        int before = issues.size();
        for (String key : tryObj.fields().keySet()) {
            if (!API_TRYOUT_KEYS.contains(key)) {
                issues.add(r1(relativeFilePath, tryLoc + " 包含不允许的字段：" + key));
            }
        }
        String testRef = validateRequiredTestRef(relativeFilePath, tryObj, tryLoc, issues);
        String lookFor = validateRequiredString(
                relativeFilePath, tryObj, tryLoc, "look_for", LOOK_FOR_MAX_LEN, issues
        );
        if (issues.size() != before) {
            return null;
        }
        return new DeliveryNote.ApiTryout(testRef, lookFor);
    }

    private static String validateRequiredString(
            String relativeFilePath,
            TypePackageReader.RawObject obj,
            String objLoc,
            String key,
            int maxCodePoints,
            List<ProgressIssue> issues
    ) {
        if (!obj.has(key)) {
            issues.add(r1(relativeFilePath, objLoc + " 缺少必填字段：" + key));
            return null;
        }
        String fieldLoc = qualifyField(objLoc, key);
        TypePackageReader.RawJsonValue val = obj.get(key);
        if (!(val instanceof TypePackageReader.RawString s)) {
            issues.add(r1(relativeFilePath, fieldLoc + " 类型错误，期望字符串"));
            return null;
        }
        if (s.value().isBlank()) {
            issues.add(r1(relativeFilePath, fieldLoc + " 不能为空白字符串"));
            return null;
        }
        if (maxCodePoints > 0) {
            int cpLen = codePointLength(s.value());
            if (cpLen > maxCodePoints) {
                issues.add(r1(
                        relativeFilePath,
                        fieldLoc + " 超过 " + maxCodePoints + " 字上限（实际 " + cpLen + " 字）"
                ));
                return null;
            }
        }
        return s.value();
    }

    private static String validateRequiredTestRef(
            String relativeFilePath,
            TypePackageReader.RawObject obj,
            String objLoc,
            List<ProgressIssue> issues
    ) {
        String raw = validateRequiredString(relativeFilePath, obj, objLoc, "test", -1, issues);
        if (raw == null) {
            return null;
        }
        String fieldLoc = qualifyField(objLoc, "test");
        String formatErr = validateTestRefFormat(fieldLoc, raw);
        if (formatErr != null) {
            issues.add(r1(relativeFilePath, formatErr));
            return null;
        }
        return raw;
    }

    private static String validateEndpointFormat(String itemLoc, String val) {
        int sp = val.indexOf(' ');
        if (sp <= 0 || sp == val.length() - 1) {
            return itemLoc + " 格式错误，期望 \"<METHOD> <PATH>\"";
        }
        String method = val.substring(0, sp);
        String path = val.substring(sp + 1);
        if (!ALLOWED_HTTP_METHODS.contains(method)) {
            return itemLoc + " 方法不在白名单：" + method;
        }
        if (containsWhitespaceOrAsciiControl(path)) {
            return itemLoc + " 路径不得包含空白或控制字符";
        }
        if (!path.startsWith("/")) {
            return itemLoc + " 路径未以 / 开头：" + path;
        }
        if (path.indexOf('?') >= 0 || path.indexOf('#') >= 0) {
            return itemLoc + " 路径不得包含 ? 或 #";
        }
        if (path.contains("//")) {
            return itemLoc + " 路径不得包含连续斜杠 //";
        }
        return null;
    }

    private static String validateTestRefFormat(String fieldLoc, String val) {
        int firstHash = val.indexOf('#');
        if (firstHash < 0 || val.indexOf('#', firstHash + 1) >= 0) {
            return fieldLoc + " 格式必须为 全限定类名#方法名";
        }
        String className = val.substring(0, firstHash);
        String methodName = val.substring(firstHash + 1);
        if (className.isEmpty() || methodName.isEmpty()) {
            return fieldLoc + " 格式必须为 全限定类名#方法名";
        }
        if (containsWhitespaceOrAsciiControl(className) || containsWhitespaceOrAsciiControl(methodName)) {
            return fieldLoc + " 格式必须为 全限定类名#方法名";
        }

        String[] dotParts = className.split("\\.", -1);
        if (dotParts.length < 2) {
            return fieldLoc + " 类名缺少包名";
        }
        for (int i = 0; i < dotParts.length - 1; i++) {
            if (!isValidSimpleJavaIdentifierNoDollar(dotParts[i])) {
                return fieldLoc + " 格式必须为 全限定类名#方法名（包名不合法）";
            }
        }
        String lastPart = dotParts[dotParts.length - 1];
        String[] innerParts = lastPart.split("\\$", -1);
        for (String inner : innerParts) {
            if (!isValidSimpleJavaIdentifierNoDollar(inner)) {
                return fieldLoc + " 格式必须为 全限定类名#方法名（类名不合法）";
            }
        }
        if (!isValidSimpleJavaIdentifierNoDollar(methodName)) {
            return fieldLoc + " 格式必须为 全限定类名#方法名（方法名不合法）";
        }
        return null;
    }

    private static boolean isValidSimpleJavaIdentifierNoDollar(String ident) {
        if (ident.isEmpty()) {
            return false;
        }
        int firstCp = ident.codePointAt(0);
        if (!Character.isJavaIdentifierStart(firstCp) || firstCp == '$') {
            return false;
        }
        int offset = Character.charCount(firstCp);
        while (offset < ident.length()) {
            int cp = ident.codePointAt(offset);
            if (!Character.isJavaIdentifierPart(cp) || cp == '$' || Character.isIdentifierIgnorable(cp)) {
                return false;
            }
            offset += Character.charCount(cp);
        }
        return true;
    }

    private static String validateRepoRelativePath(String itemLoc, String val) {
        if (val.indexOf('\\') >= 0) {
            return itemLoc + " 仓库相对路径不得含反斜杠";
        }
        if (containsAsciiControl(val)) {
            return itemLoc + " 仓库相对路径不得含控制字符";
        }
        if (val.startsWith("/")) {
            return itemLoc + " 仓库相对路径不得以 / 开头";
        }
        String body = val.endsWith("/") ? val.substring(0, val.length() - 1) : val;
        if (body.isEmpty() || body.endsWith("/")) {
            return itemLoc + " 仓库相对路径不得含空路径段";
        }
        String[] segments = body.split("/", -1);
        for (String seg : segments) {
            if (seg.isEmpty()) {
                return itemLoc + " 仓库相对路径不得含空路径段";
            }
            if (".".equals(seg)) {
                return itemLoc + " 仓库相对路径不得含 . 段";
            }
            if ("..".equals(seg)) {
                return itemLoc + " 仓库相对路径不得含 .. 段";
            }
            if (!seg.trim().equals(seg) || !seg.strip().equals(seg)) {
                return itemLoc + " 仓库相对路径段首尾不得含空白";
            }
        }
        return null;
    }

    private static boolean containsWhitespaceOrAsciiControl(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x1F || c == 0x7F || Character.isWhitespace(c)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsAsciiControl(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x1F || c == 0x7F) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasBom(byte[] bytes) {
        if (bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xEF
                && (bytes[1] & 0xFF) == 0xBB
                && (bytes[2] & 0xFF) == 0xBF) {
            return true;
        }
        if (bytes.length >= 2) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            if ((b0 == 0xFE && b1 == 0xFF) || (b0 == 0xFF && b1 == 0xFE)) {
                return true;
            }
        }
        if (bytes.length >= 4
                && bytes[0] == 0x00
                && bytes[1] == 0x00
                && (bytes[2] & 0xFF) == 0xFE
                && (bytes[3] & 0xFF) == 0xFF) {
            return true;
        }
        return false;
    }

    private static String qualifyField(String objLoc, String key) {
        return "顶层".equals(objLoc) ? key : objLoc + "." + key;
    }

    private static int codePointLength(String s) {
        return s.codePointCount(0, s.length());
    }

    private static ProgressIssue r1(String file, String message) {
        return new ProgressIssue(file, "R1", message);
    }

    private static NoteReadOutcome singleFailure(String file, String rawTopLevelStep, String message) {
        return new NoteReadOutcome(null, rawTopLevelStep, List.of(r1(file, message)));
    }

    private static NoteReadOutcome finishFailure(String rawTopLevelStep, List<ProgressIssue> issues) {
        List<ProgressIssue> sorted = new ArrayList<>(issues);
        sorted.sort(ProgressIssue.COMPARATOR);
        return new NoteReadOutcome(null, rawTopLevelStep, sorted);
    }
}
