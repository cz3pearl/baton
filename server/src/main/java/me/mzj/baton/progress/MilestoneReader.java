package me.mzj.baton.progress;

import me.mzj.baton.progress.ProgressDtos.MilestoneMetaEntry;
import me.mzj.baton.progress.ProgressDtos.MilestoneReportDetail;
import me.mzj.baton.progress.ProgressDtos.MilestoneSectionDetail;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 按构建进度设计文档第三节第 3 小节与第四节第 5.5 小节只读解析阶段里程碑归档文件（docs/milestones/stage-&lt;键&gt;.md）。
 * 严格要求非符号链接的无 BOM UTF-8 普通文件；解码失败时返回归属该文件的 R2 问题。
 */
public final class MilestoneReader {

    private static final Pattern META_BULLET = Pattern.compile("^-\\s+\\*\\*(.+?)\\*\\*[：:]\\s*(.+)$");
    private static final Pattern SUB_HEADING = Pattern.compile("^###\\s+(.+)$");
    private static final Pattern HIGHLIGHT_ITEM = Pattern.compile("^(?:[0-9]+\\.|-)\\s+\\*\\*(.+?)\\*\\*(.*)$");
    private static final Pattern CODE_FENCE = Pattern.compile("^(`{3,}|~{3,})");

    private static final int MAX_SECTION_SUMMARY_ITEMS = 6;
    private static final int MAX_SUMMARY_CODE_POINTS = 140;

    private MilestoneReader() {
    }

    public sealed interface MilestoneReadResult permits MilestoneReadResult.Ok, MilestoneReadResult.Failed {
        record Ok(MilestoneReportDetail report) implements MilestoneReadResult {
            public Ok {
                Objects.requireNonNull(report, "report");
            }
        }

        record Failed(ProgressIssue issue) implements MilestoneReadResult {
            public Failed {
                Objects.requireNonNull(issue, "issue");
            }
        }
    }

    public static MilestoneReadResult read(Path milestonePath, String relPath) {
        Objects.requireNonNull(milestonePath, "milestonePath");
        Objects.requireNonNull(relPath, "relPath");

        if (!Files.exists(milestonePath, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(milestonePath)
                || !Files.isRegularFile(milestonePath, LinkOption.NOFOLLOW_LINKS)) {
            return fail(relPath, "里程碑文件读不出：路径不是非符号链接的普通文件");
        }

        String decoded;
        try {
            byte[] bytes = Files.readAllBytes(milestonePath);
            if (PlanReader.hasBom(bytes)) {
                return fail(relPath, "里程碑文件读不出：不是合法的无 BOM UTF-8 文本");
            }
            decoded = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException ex) {
            return fail(relPath, "里程碑文件读不出：不是合法的无 BOM UTF-8 文本");
        } catch (IOException ex) {
            return fail(relPath, "里程碑文件读不出：不是合法的无 BOM UTF-8 文本");
        }

        String normalized = decoded.replace("\r\n", "\n").replace("\r", "\n");
        String[] lines = normalized.split("\n", -1);

        String documentTitle = "";
        List<MilestoneMetaEntry> metadata = new ArrayList<>();
        List<MilestoneSectionDetail> sections = new ArrayList<>();

        String activeFence = null;
        boolean seenFirstH2 = false;
        String currentH2 = null;
        List<String> currentSectionLines = new ArrayList<>();

        for (String line : lines) {
            activeFence = updateFenceState(activeFence, line);

            if (activeFence == null) {
                if (!seenFirstH2 && documentTitle.isEmpty() && line.startsWith("# ") && !line.startsWith("## ")) {
                    documentTitle = line.substring(2).trim();
                    continue;
                }

                if (line.startsWith("## ") && !line.startsWith("### ")) {
                    if (currentH2 != null) {
                        sections.add(buildSectionDetail(currentH2, currentSectionLines));
                    }
                    seenFirstH2 = true;
                    currentH2 = line.substring(3).trim();
                    currentSectionLines = new ArrayList<>();
                    continue;
                }

                if (!seenFirstH2) {
                    Matcher mm = META_BULLET.matcher(line.trim());
                    if (mm.matches()) {
                        String label = mm.group(1).trim();
                        String value = mm.group(2).trim();
                        if (!label.isEmpty() && !value.isEmpty()) {
                            metadata.add(new MilestoneMetaEntry(label, value));
                        }
                    }
                    continue;
                }
            }

            if (currentH2 != null) {
                currentSectionLines.add(line);
            }
        }

        if (currentH2 != null) {
            sections.add(buildSectionDetail(currentH2, currentSectionLines));
        }

        if (documentTitle.isEmpty()) {
            documentTitle = relPath;
        }

        return new MilestoneReadResult.Ok(new MilestoneReportDetail(
                documentTitle,
                metadata,
                sections,
                normalized
        ));
    }

    private static MilestoneSectionDetail buildSectionDetail(String heading, List<String> rawLines) {
        int start = 0;
        int end = rawLines.size();
        while (start < end && rawLines.get(start).isBlank()) {
            start++;
        }
        while (end > start && rawLines.get(end - 1).isBlank()) {
            end--;
        }
        while (end > start && "---".equals(rawLines.get(end - 1).trim())) {
            end--;
            while (end > start && rawLines.get(end - 1).isBlank()) {
                end--;
            }
        }

        List<String> trimmedLines = rawLines.subList(start, end);
        String contentMarkdown = String.join("\n", trimmedLines);
        List<String> summary = extractSectionSummary(trimmedLines);
        return new MilestoneSectionDetail(heading, summary, contentMarkdown);
    }

    private static List<String> extractSectionSummary(List<String> lines) {
        List<String> highlights = new ArrayList<>();
        String firstProseFallback = null;
        String activeFence = null;

        for (String line : lines) {
            String prevFence = activeFence;
            activeFence = updateFenceState(activeFence, line);
            if (prevFence != null || activeFence != null) {
                continue;
            }
            String trimmed = line.trim();
            if (trimmed.isEmpty() || "---".equals(trimmed) || trimmed.startsWith("|")) {
                continue;
            }

            Matcher subMatcher = SUB_HEADING.matcher(trimmed);
            if (subMatcher.matches()) {
                addSummaryItem(highlights, cleanInlineMarkdown(subMatcher.group(1)));
                if (highlights.size() >= MAX_SECTION_SUMMARY_ITEMS) {
                    break;
                }
                continue;
            }

            Matcher itemMatcher = HIGHLIGHT_ITEM.matcher(trimmed);
            if (itemMatcher.matches()) {
                String lead = cleanInlineMarkdown(itemMatcher.group(1));
                String rest = cleanInlineMarkdown(itemMatcher.group(2));
                String combined = rest.isEmpty() ? lead : (lead + rest);
                addSummaryItem(highlights, combined);
                if (highlights.size() >= MAX_SECTION_SUMMARY_ITEMS) {
                    break;
                }
                continue;
            }

            if (firstProseFallback == null && !trimmed.startsWith("#")) {
                firstProseFallback = cleanInlineMarkdown(trimmed);
            }
        }

        if (highlights.isEmpty() && firstProseFallback != null && !firstProseFallback.isEmpty()) {
            addSummaryItem(highlights, firstProseFallback);
        }
        return highlights;
    }

    private static void addSummaryItem(List<String> list, String text) {
        String normalized = text == null ? "" : text.trim();
        if (normalized.endsWith("：") || normalized.endsWith(":")) {
            normalized = normalized.substring(0, normalized.length() - 1).trim();
        }
        if (normalized.isEmpty()) {
            return;
        }
        if (normalized.codePointCount(0, normalized.length()) > MAX_SUMMARY_CODE_POINTS) {
            int cut = normalized.offsetByCodePoints(0, MAX_SUMMARY_CODE_POINTS);
            normalized = normalized.substring(0, cut) + "…";
        }
        if (!list.contains(normalized)) {
            list.add(normalized);
        }
    }

    private static String cleanInlineMarkdown(String raw) {
        if (raw == null) {
            return "";
        }
        return raw
                .replace("**", "")
                .replace("`", "")
                .trim();
    }

    private static String updateFenceState(String activeFence, String line) {
        String stripped = line.stripLeading();
        Matcher fm = CODE_FENCE.matcher(stripped);
        if (!fm.find()) {
            return activeFence;
        }
        String marker = fm.group(1);
        if (activeFence == null) {
            return marker;
        }
        if (marker.charAt(0) == activeFence.charAt(0)
                && marker.length() >= activeFence.length()
                && stripped.substring(marker.length()).isBlank()) {
            return null;
        }
        return activeFence;
    }

    private static MilestoneReadResult.Failed fail(String file, String message) {
        return new MilestoneReadResult.Failed(new ProgressIssue(file, "R2", message));
    }
}
