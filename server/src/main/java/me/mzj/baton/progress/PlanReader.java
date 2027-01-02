package me.mzj.baton.progress;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 按构建进度设计文档第三节第 3 小节读取仓库唯一的实施计划第三节（阶段总览，可选）与第四节（各阶段步骤，必选）。
 */
public final class PlanReader {

    private static final String PLAN_PREFIX = "implementation-plan-v";
    private static final String PLAN_SUFFIX = ".md";
    private static final String SECTION_3_PREFIX = "## 三、";
    private static final String SECTION_4_PREFIX = "## 四、";
    private static final String NEXT_H2_PREFIX = "## ";
    private static final String SEC3_TABLE_HEADER = "| 阶段 | 内容 | 里程碑：怎么验证 |";
    private static final String TABLE_HEADER = "| 步骤 | 做什么 | 验收 | 规范 |";

    private static final Pattern SEC3_STAGE_CELL = Pattern.compile("^([0-9]|P)\\s+(.+)$");
    private static final Pattern STAGE_HEADING = Pattern.compile("^### 阶段 ([0-9]|P)：(.+)$");
    private static final Pattern TABLE_SEPARATOR = Pattern.compile("^\\|(\\s*:?-+:?\\s*\\|)+$");
    private static final Pattern STEP_ID = Pattern.compile("^(?:[0-9]+|P)(?:\\.[0-9]+)+[a-z]?$");

    private static final int SHORT_TITLE_MAX_CODE_POINTS = 30;

    private enum TableState {
        OUTSIDE_TABLE,
        EXPECT_SEPARATOR,
        IN_STEP_ROWS,
        AFTER_STAGE_TABLE
    }

    private record Section3StageOverview(String stageScope, String milestoneTarget) {
    }

    private PlanReader() {
    }

    public sealed interface PlanReadResult permits PlanReadResult.Ok, PlanReadResult.Failed {
        record Ok(ImplementationPlan plan) implements PlanReadResult {
            public Ok {
                Objects.requireNonNull(plan, "plan");
            }
        }

        record Failed(ProgressIssue issue) implements PlanReadResult {
            public Failed {
                Objects.requireNonNull(issue, "issue");
            }
        }
    }

    public static PlanReadResult read(Path repoRoot) {
        Objects.requireNonNull(repoRoot, "repoRoot");

        Path docsDir = repoRoot.resolve("docs");
        if (!Files.exists(docsDir, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(docsDir)
                || !Files.isDirectory(docsDir, LinkOption.NOFOLLOW_LINKS)) {
            return fail("docs/", "计划读不出：docs/ 目录不存在或不是目录");
        }

        List<Path> matchedFiles = new ArrayList<>();
        try (Stream<Path> stream = Files.list(docsDir)) {
            stream.forEach(entry -> {
                Path fileNamePath = entry.getFileName();
                if (fileNamePath != null) {
                    String name = fileNamePath.toString();
                    if (name.startsWith(PLAN_PREFIX) && name.endsWith(PLAN_SUFFIX)) {
                        matchedFiles.add(entry);
                    }
                }
            });
        } catch (IOException ex) {
            return fail("docs/", "计划读不出：无法读取 docs/ 目录：" + ex.getMessage());
        }

        matchedFiles.sort(Comparator.comparing(p -> p.getFileName().toString()));
        if (matchedFiles.isEmpty()) {
            return fail("docs/", "计划读不出：docs/ 下找不到 implementation-plan-v*.md");
        }
        if (matchedFiles.size() > 1) {
            String names = matchedFiles.stream()
                    .map(p -> p.getFileName().toString())
                    .collect(Collectors.joining("、"));
            return fail("docs/", "计划读不出：docs/ 下存在多个 implementation-plan-v*.md（" + names + "）");
        }

        Path planPath = matchedFiles.get(0);
        String planName = planPath.getFileName().toString();
        String planRelPath = "docs/" + planName;
        if (Files.isSymbolicLink(planPath) || !Files.isRegularFile(planPath, LinkOption.NOFOLLOW_LINKS)) {
            return fail(planRelPath, "计划读不出：计划路径不是普通文件");
        }

        String decoded;
        try {
            byte[] bytes = Files.readAllBytes(planPath);
            if (hasBom(bytes)) {
                return fail(planRelPath, "计划读不出：计划文件不是合法的无 BOM UTF-8 文本");
            }
            decoded = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException ex) {
            return fail(planRelPath, "计划读不出：计划文件不是合法的无 BOM UTF-8 文本");
        } catch (IOException ex) {
            return fail(planRelPath, "计划读不出：计划文件不是合法的无 BOM UTF-8 文本");
        }

        String[] lines = decoded.split("\\r?\\n", -1);

        int sec3HeadingIdx = -1;
        int sec3Count = 0;
        int sec4HeadingIdx = -1;
        int sec4Count = 0;
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].startsWith(SECTION_3_PREFIX)) {
                sec3Count++;
                if (sec3HeadingIdx < 0) {
                    sec3HeadingIdx = i;
                }
            }
            if (lines[i].startsWith(SECTION_4_PREFIX)) {
                sec4Count++;
                if (sec4HeadingIdx < 0) {
                    sec4HeadingIdx = i;
                }
            }
        }
        if (sec4Count == 0) {
            return fail(planRelPath, "计划读不出：缺少第四节（## 四、）");
        }
        if (sec4Count > 1) {
            return fail(planRelPath, "计划读不出：存在多个第四节标题（## 四、）");
        }
        if (sec3Count > 1) {
            return fail(planRelPath, "计划读不出：存在多个第三节标题（## 三、）");
        }
        if (sec3Count == 1 && sec3HeadingIdx > sec4HeadingIdx) {
            return fail(planRelPath, "计划读不出：第三节（## 三、）出现在第四节之后");
        }

        Map<String, Section3StageOverview> sec3OverviewByKey = new LinkedHashMap<>();
        boolean hasSec3Table = false;
        if (sec3Count == 1) {
            int sec3Start = sec3HeadingIdx + 1;
            int sec3End = sec4HeadingIdx;
            for (int i = sec3Start; i < sec4HeadingIdx; i++) {
                if (lines[i].startsWith(NEXT_H2_PREFIX)) {
                    sec3End = i;
                    break;
                }
            }

            for (int idx = sec3Start; idx < sec3End; idx++) {
                String line = lines[idx];
                int lineNo = idx + 1;
                if (!line.startsWith("|") && hasLeadingWhitespaceBeforePipe(line)) {
                    return fail(planRelPath, "计划读不出：第 " + lineNo + " 行第三节存在带前导空白的表格行");
                }
                if (line.startsWith("|")) {
                    hasSec3Table = true;
                }
            }

            if (hasSec3Table) {
                TableState sec3State = TableState.OUTSIDE_TABLE;
                int sec3Rows = 0;
                for (int idx = sec3Start; idx < sec3End; idx++) {
                    String line = lines[idx];
                    int lineNo = idx + 1;

                    if (sec3State == TableState.EXPECT_SEPARATOR) {
                        if (!isValidColumnSeparator(line, 3)) {
                            return fail(planRelPath, "计划读不出：第 " + lineNo + " 行第三节缺少合法的 3 列分隔行");
                        }
                        sec3State = TableState.IN_STEP_ROWS;
                        sec3Rows = 0;
                        continue;
                    }

                    if (line.startsWith("#")) {
                        return fail(planRelPath, "计划读不出：第 " + lineNo + " 行第三节存在未识别的子标题");
                    }

                    if (line.startsWith("|")) {
                        if (sec3State == TableState.OUTSIDE_TABLE) {
                            if (!SEC3_TABLE_HEADER.equals(line)) {
                                return fail(planRelPath, "计划读不出：第 " + lineNo + " 行第三节阶段总览表头不合法");
                            }
                            sec3State = TableState.EXPECT_SEPARATOR;
                        } else if (sec3State == TableState.AFTER_STAGE_TABLE) {
                            return fail(planRelPath, "计划读不出：第 " + lineNo + " 行第三节出现多张表格");
                        } else if (sec3State == TableState.IN_STEP_ROWS) {
                            if (line.length() < 2 || !line.endsWith("|")) {
                                return fail(planRelPath, "计划读不出：第 " + lineNo + " 行不是合法的 3 列阶段总览行");
                            }
                            String[] rawCells = line.substring(1, line.length() - 1).split("\\|", -1);
                            if (rawCells.length != 3) {
                                return fail(planRelPath, "计划读不出：第 " + lineNo + " 行不是合法的 3 列阶段总览行");
                            }
                            String stageCell = rawCells[0].trim();
                            String stageScope = rawCells[1].trim();
                            String milestoneTarget = rawCells[2].trim();
                            Matcher sm = SEC3_STAGE_CELL.matcher(stageCell);
                            if (!sm.matches() || sm.group(2).trim().isEmpty()) {
                                return fail(planRelPath, "计划读不出：第 " + lineNo + " 行第三节阶段列不合法：" + stageCell);
                            }
                            String stageKey = sm.group(1);
                            if (stageScope.isBlank() || milestoneTarget.isBlank()) {
                                return fail(planRelPath, "计划读不出：第 " + lineNo + " 行第三节阶段 " + stageKey + " 存在空单元格");
                            }
                            if (sec3OverviewByKey.containsKey(stageKey)) {
                                return fail(planRelPath, "计划读不出：第三节阶段键重复：" + stageKey);
                            }
                            sec3OverviewByKey.put(stageKey, new Section3StageOverview(stageScope, milestoneTarget));
                            sec3Rows++;
                        }
                        continue;
                    }

                    if (sec3State == TableState.IN_STEP_ROWS) {
                        if (sec3Rows == 0) {
                            return fail(planRelPath, "计划读不出：第三节阶段总览表格为空");
                        }
                        sec3State = TableState.AFTER_STAGE_TABLE;
                    }
                }

                boolean sec3Complete = (sec3State == TableState.IN_STEP_ROWS && sec3Rows > 0)
                        || sec3State == TableState.AFTER_STAGE_TABLE;
                if (!sec3Complete) {
                    return fail(planRelPath, "计划读不出：第三节阶段总览表格不完整或为空");
                }
            }
        }

        int startIdx = sec4HeadingIdx + 1;
        int endIdx = lines.length;
        for (int i = startIdx; i < lines.length; i++) {
            if (lines[i].startsWith(NEXT_H2_PREFIX)) {
                endIdx = i;
                break;
            }
        }

        List<RawPlanStage> rawStages = new ArrayList<>();
        List<ImplementationPlan.PlanStep> stepsInOrder = new ArrayList<>();
        Map<String, ImplementationPlan.PlanStep> stepsById = new LinkedHashMap<>();
        Set<String> seenStageKeys = new LinkedHashSet<>();

        String currentStageKey = null;
        String currentStageName = null;
        String currentStageRawTitle = null;
        List<ImplementationPlan.PlanStep> currentStageSteps = null;
        TableState state = TableState.OUTSIDE_TABLE;
        int rowCount = 0;

        for (int idx = startIdx; idx < endIdx; idx++) {
            String line = lines[idx];
            int lineNo = idx + 1;

            if (state == TableState.EXPECT_SEPARATOR) {
                if (!isValidColumnSeparator(line, 4)) {
                    return fail(planRelPath, "计划读不出：第 " + lineNo + " 行缺少合法的 4 列分隔行");
                }
                state = TableState.IN_STEP_ROWS;
                rowCount = 0;
                continue;
            }

            if (line.startsWith("#")) {
                if (currentStageKey != null) {
                    boolean prevComplete = (state == TableState.IN_STEP_ROWS && rowCount > 0)
                            || state == TableState.AFTER_STAGE_TABLE;
                    if (!prevComplete) {
                        return fail(planRelPath, "计划读不出：阶段 " + currentStageKey + " 缺少步骤表格或步骤为空");
                    }
                    rawStages.add(new RawPlanStage(
                            currentStageKey, currentStageName, currentStageRawTitle, currentStageSteps
                    ));
                }

                Matcher m = STAGE_HEADING.matcher(line);
                if (!m.matches()) {
                    return fail(planRelPath, "计划读不出：第 " + lineNo + " 行存在未识别的标题");
                }
                String stageKey = m.group(1);
                String rawTitle = m.group(2);
                if (!seenStageKeys.add(stageKey)) {
                    return fail(planRelPath, "计划读不出：阶段键重复：" + stageKey);
                }
                int parenIdx = rawTitle.indexOf('（');
                String stageName = parenIdx >= 0 ? rawTitle.substring(0, parenIdx) : rawTitle;
                if (stageName.isBlank()) {
                    return fail(planRelPath, "计划读不出：第 " + lineNo + " 行阶段名称为空");
                }

                currentStageKey = stageKey;
                currentStageName = stageName;
                currentStageRawTitle = rawTitle;
                currentStageSteps = new ArrayList<>();
                state = TableState.OUTSIDE_TABLE;
                rowCount = 0;
                continue;
            }

            if (!line.startsWith("|") && hasLeadingWhitespaceBeforePipe(line)) {
                return fail(planRelPath, "计划读不出：第 " + lineNo + " 行存在带前导空白的表格行");
            }

            if (line.startsWith("|")) {
                if (currentStageKey == null) {
                    return fail(planRelPath, "计划读不出：第 " + lineNo + " 行表格出现在阶段标题之前");
                }
                if (state == TableState.OUTSIDE_TABLE) {
                    if (!TABLE_HEADER.equals(line)) {
                        return fail(planRelPath, "计划读不出：第 " + lineNo + " 行表头不合法");
                    }
                    state = TableState.EXPECT_SEPARATOR;
                } else if (state == TableState.AFTER_STAGE_TABLE) {
                    return fail(planRelPath, "计划读不出：第 " + lineNo + " 行同一阶段内出现多张表格");
                } else if (state == TableState.IN_STEP_ROWS) {
                    if (line.length() < 2 || !line.endsWith("|")) {
                        return fail(planRelPath, "计划读不出：第 " + lineNo + " 行不是合法的 4 列步骤行");
                    }
                    String[] rawCells = line.substring(1, line.length() - 1).split("\\|", -1);
                    if (rawCells.length != 4) {
                        return fail(planRelPath, "计划读不出：第 " + lineNo + " 行不是合法的 4 列步骤行");
                    }
                    String step = rawCells[0].trim();
                    String whatToDo = rawCells[1].trim();
                    String acceptance = rawCells[2].trim();
                    String spec = rawCells[3].trim();
                    if (!STEP_ID.matcher(step).matches()) {
                        return fail(planRelPath, "计划读不出：第 " + lineNo + " 行步骤编号不合法：" + step);
                    }
                    if (whatToDo.isBlank() || acceptance.isBlank() || spec.isBlank()) {
                        return fail(planRelPath, "计划读不出：第 " + lineNo + " 行步骤 " + step + " 存在空单元格");
                    }
                    if (stepsById.containsKey(step)) {
                        return fail(planRelPath, "计划读不出：步骤编号重复：" + step);
                    }
                    String shortTitle = computeShortTitle(whatToDo);
                    int orderIndex = stepsInOrder.size();
                    ImplementationPlan.PlanStep planStep = new ImplementationPlan.PlanStep(
                            step, currentStageKey, orderIndex, shortTitle, whatToDo, acceptance, spec
                    );
                    currentStageSteps.add(planStep);
                    stepsInOrder.add(planStep);
                    stepsById.put(step, planStep);
                    rowCount++;
                }
                continue;
            }

            if (state == TableState.IN_STEP_ROWS) {
                if (rowCount == 0) {
                    return fail(planRelPath, "计划读不出：阶段 " + currentStageKey + " 缺少步骤表格或步骤为空");
                }
                state = TableState.AFTER_STAGE_TABLE;
            }
        }

        if (currentStageKey == null) {
            return fail(planRelPath, "计划读不出：第四节未包含完整的阶段与步骤表格");
        }
        boolean lastStageComplete = (state == TableState.IN_STEP_ROWS && rowCount > 0)
                || state == TableState.AFTER_STAGE_TABLE;
        if (!lastStageComplete) {
            return fail(planRelPath, "计划读不出：第四节未包含完整的阶段与步骤表格");
        }
        rawStages.add(new RawPlanStage(
                currentStageKey, currentStageName, currentStageRawTitle, currentStageSteps
        ));
        if (rawStages.isEmpty()) {
            return fail(planRelPath, "计划读不出：第四节未包含完整的阶段与步骤表格");
        }

        if (hasSec3Table && !sec3OverviewByKey.keySet().equals(seenStageKeys)) {
            return fail(planRelPath, "计划读不出：第三节阶段总览与第四节阶段键集合不一致");
        }

        List<ImplementationPlan.PlanStage> stages = new ArrayList<>(rawStages.size());
        for (RawPlanStage raw : rawStages) {
            Section3StageOverview sec3 = sec3OverviewByKey.get(raw.key());
            String stageScope = sec3 != null ? sec3.stageScope() : "";
            String milestoneTarget = sec3 != null ? sec3.milestoneTarget() : "";
            stages.add(new ImplementationPlan.PlanStage(
                    raw.key(),
                    raw.name(),
                    raw.rawHeadingTitle(),
                    stageScope,
                    milestoneTarget,
                    raw.steps()
            ));
        }

        return new PlanReadResult.Ok(
                new ImplementationPlan(planRelPath, stages, stepsInOrder, stepsById)
        );
    }

    private record RawPlanStage(
            String key,
            String name,
            String rawHeadingTitle,
            List<ImplementationPlan.PlanStep> steps
    ) {
    }

    public static String computeShortTitle(String whatToDo) {
        Objects.requireNonNull(whatToDo, "whatToDo");
        int colonIdx = whatToDo.indexOf('：');
        if (colonIdx > 0) {
            String prefix = whatToDo.substring(0, colonIdx);
            if (prefix.codePointCount(0, prefix.length()) <= SHORT_TITLE_MAX_CODE_POINTS) {
                return prefix;
            }
        }
        if (whatToDo.codePointCount(0, whatToDo.length()) <= SHORT_TITLE_MAX_CODE_POINTS) {
            return whatToDo;
        }
        int endOffset = whatToDo.offsetByCodePoints(0, SHORT_TITLE_MAX_CODE_POINTS);
        return whatToDo.substring(0, endOffset) + "…";
    }

    static boolean hasBom(byte[] bytes) {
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
        return false;
    }

    private static boolean isValidColumnSeparator(String line, int expectedCols) {
        if (line.length() < 2 || !line.startsWith("|") || !line.endsWith("|")) {
            return false;
        }
        if (!TABLE_SEPARATOR.matcher(line).matches()) {
            return false;
        }
        String[] cols = line.substring(1, line.length() - 1).split("\\|", -1);
        return cols.length == expectedCols;
    }

    private static boolean hasLeadingWhitespaceBeforePipe(String line) {
        return line.stripLeading().startsWith("|") || line.trim().startsWith("|");
    }

    private static PlanReadResult.Failed fail(String file, String message) {
        return new PlanReadResult.Failed(new ProgressIssue(file, "R2", message));
    }
}
