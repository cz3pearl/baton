package me.mzj.baton.lang.ai;

import com.fasterxml.jackson.databind.JsonNode;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 随语言版本一起管理的类路径提示词模板资源读取与渲染器（计划 4.5 与第九节）：
 * <ul>
 *   <li>从类路径 {@code /baton/prompts/<slug>/<promptVersion>.txt} 读取 UTF-8 提示词模板文本，
 *       严格校验版本名合法、模板非空、至少含一个非空白字符且不含 {@code \u0000}；</li>
 *   <li>{@link #renderPrompt(AiCallKind, String, String)} 将紧凑规范化固定输入 JSON 填入 {@code {{INPUT_JSON}}} 槽位以生成真实模型提示词；</li>
 *   <li>{@link #formatDeterministicTracePrompt(AiCallKind, String, String)} 按 {@code docs/tests/README.md} 三、8（九）3
 *       构造确定性留痕提示词 {@code "[baton-prompt/" + promptVersion + "] " + callKind + "\n" + realCompactJson}。</li>
 * </ul>
 */
public final class PromptTemplateLoader {

    public static final String INPUT_JSON_PLACEHOLDER = "{{INPUT_JSON}}";
    public static final Pattern PROMPT_VERSION_PATTERN = Pattern.compile("^[a-zA-Z0-9._-]{1,32}$");
    private static final Pattern SLUG_PATTERN = Pattern.compile("^[a-z][a-z0-9_]{0,63}$");
    private static final String RESOURCE_PREFIX = "/baton/prompts/";

    private PromptTemplateLoader() {
    }

    public static boolean isValidPromptVersion(String promptVersion) {
        return promptVersion != null && PROMPT_VERSION_PATTERN.matcher(promptVersion).matches();
    }

    public static String resourcePath(AiCallKind callKind, String promptVersion) {
        Objects.requireNonNull(callKind, "callKind");
        return resourcePath(callKind.slug(), promptVersion);
    }

    public static String resourcePath(String slug, String promptVersion) {
        if (slug == null || !SLUG_PATTERN.matcher(slug).matches()) {
            throw new AiException(AiErrorCode.FORMAT_VALUE_INVALID, "非法的提示词模板目录标识: " + slug);
        }
        if (!isValidPromptVersion(promptVersion)) {
            throw new AiException(AiErrorCode.FORMAT_VALUE_INVALID, "非法的提示词模板版本号: " + promptVersion);
        }
        return RESOURCE_PREFIX + slug + "/" + promptVersion + ".txt";
    }

    /**
     * 从类路径读取并校验 {@code /baton/prompts/<slug>/<promptVersion>.txt} 模板原文。
     */
    public static String loadTemplate(AiCallKind callKind, String promptVersion) {
        Objects.requireNonNull(callKind, "callKind");
        return loadTemplate(callKind.slug(), promptVersion);
    }

    /**
     * 从类路径读取并校验 {@code /baton/prompts/<slug>/<promptVersion>.txt} 模板原文。
     */
    public static String loadTemplate(String slug, String promptVersion) {
        String path = resourcePath(slug, promptVersion);
        final String content;
        try (InputStream in = PromptTemplateLoader.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new AiException(
                        AiErrorCode.FORMAT_VALUE_INVALID,
                        "类路径中未找到提示词模板资源: " + path
                );
            }
            content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("读取提示词模板资源失败: " + path, ex);
        }
        validateTemplateText(content, path);
        return content;
    }

    /**
     * 读取类路径提示词模板并将紧凑规范化输入 JSON 渲染填入 {@code {{INPUT_JSON}}} 槽位。
     */
    public static String renderPrompt(AiCallKind callKind, String promptVersion, JsonNode canonicalInput) {
        Objects.requireNonNull(canonicalInput, "canonicalInput");
        return renderPrompt(callKind, promptVersion, CanonicalJsonPrinter.printCompactJsonNode(canonicalInput));
    }

    /**
     * 读取类路径提示词模板并将紧凑规范化输入 JSON 渲染填入 {@code {{INPUT_JSON}}} 槽位。
     */
    public static String renderPrompt(AiCallKind callKind, String promptVersion, String compactCanonicalInputJson) {
        Objects.requireNonNull(callKind, "callKind");
        Objects.requireNonNull(compactCanonicalInputJson, "compactCanonicalInputJson");
        String template = loadTemplate(callKind, promptVersion);
        if (template.contains(INPUT_JSON_PLACEHOLDER)) {
            return template.replace(INPUT_JSON_PLACEHOLDER, compactCanonicalInputJson);
        }
        return template + "\n" + compactCanonicalInputJson;
    }

    /**
     * 构造假 AI 与测试能力确定性留痕提示词文本：
     * {@code "[baton-prompt/" + promptVersion + "] " + callKind + "\n" + compactRealInputJson}。
     */
    public static String formatDeterministicTracePrompt(
            AiCallKind callKind,
            String promptVersion,
            String compactRealInputJson
    ) {
        Objects.requireNonNull(callKind, "callKind");
        return formatDeterministicTracePrompt(callKind.label(), promptVersion, compactRealInputJson);
    }

    public static String formatDeterministicTracePrompt(
            String callKindLabel,
            String promptVersion,
            String compactRealInputJson
    ) {
        Objects.requireNonNull(callKindLabel, "callKindLabel");
        Objects.requireNonNull(promptVersion, "promptVersion");
        Objects.requireNonNull(compactRealInputJson, "compactRealInputJson");
        return "[baton-prompt/" + promptVersion + "] " + callKindLabel + "\n" + compactRealInputJson;
    }

    static void validateTemplateText(String content, String sourceLabel) {
        if (content == null || content.isEmpty() || !LexChars.hasNonWhiteSpace(content)) {
            throw new AiException(AiErrorCode.FORMAT_VALUE_INVALID, "提示词模板内容不能为空或纯空白: " + sourceLabel);
        }
        if (content.indexOf('\0') >= 0) {
            throw new AiException(AiErrorCode.FORMAT_VALUE_INVALID, "提示词模板内容不能包含 NUL 字符: " + sourceLabel);
        }
    }
}
