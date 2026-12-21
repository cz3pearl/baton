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
 * 按构建进度设计文档第三节第 3 小节读取仓库唯一的实施计划第四节。
 */
public final class PlanReader {

    private static final String PLAN_PREFIX = "implementation-plan-v";
    private static final String PLAN_SUFFIX = ".md";
    private static final String SECTION_4_PREFIX = "## 四、";
    private static final String NEXT_H2_PREFIX = "## ";
    private static final String TABLE_HEADER = "| 步骤 | 做什么 | 验收 | 规范 |";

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

        int sec4HeadingIdx = -1;
        int sec4Count = 0;
        for (int i = 0; i < lines.length; i++) {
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

        int startIdx = sec4HeadingIdx + 1;
        int endIdx = lines.length;
        for (int i = startIdx; i < lines.length; i++) {
            if (lines[i].startsWith(NEXT_H2_PREFIX)) {
                endIdx = i;
                break;
            }
        }

        List<ImplementationPlan.PlanStage> stages = new ArrayList<>();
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
                if (!isValidFourColumnSeparator(line)) {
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
                    stages.add(new ImplementationPlan.PlanStage(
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
        stages.add(new ImplementationPlan.PlanStage(
                currentStageKey, currentStageName, currentStageRawTitle, currentStageSteps
        ));
        if (stages.isEmpty()) {
            return fail(planRelPath, "计划读不出：第四节未包含完整的阶段与步骤表格");
        }

        return new PlanReadResult.Ok(
                new ImplementationPlan(planRelPath, stages, stepsInOrder, stepsById)
        );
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
        return false;
    }

    private static boolean isValidFourColumnSeparator(String line) {
        if (line.length() < 2 || !line.startsWith("|") || !line.endsWith("|")) {
            return false;
        }
        if (!TABLE_SEPARATOR.matcher(line).matches()) {
            return false;
        }
        String[] cols = line.substring(1, line.length() - 1).split("\\|", -1);
        return cols.length == 4;
    }

    private static boolean hasLeadingWhitespaceBeforePipe(String line) {
        return line.stripLeading().startsWith("|") || line.trim().startsWith("|");
    }

    private static PlanReadResult.Failed fail(String file, String message) {
        return new PlanReadResult.Failed(new ProgressIssue(file, "R2", message));
    }
}
