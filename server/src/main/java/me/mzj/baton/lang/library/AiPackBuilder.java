package me.mzj.baton.lang.library;

import me.mzj.baton.lang.library.ExportResult.ReferencedTypeVersion;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.model.TypePackageWriter;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

/**
 * 外部模型协作包（{@code ai-pack}）拼装器与说明文字唯一类路径加载入口（计划 2.7，见 {@code docs/design/import-export.md} 第三节）。
 * 零 Spring 依赖；说明文字唯一来源为构建期打入类路径的 {@code /baton/types/ai-instructions.txt}。
 */
public final class AiPackBuilder {

    public static final String INSTRUCTIONS_CLASSPATH_RESOURCE = "/baton/types/ai-instructions.txt";
    public static final String CURRENT_PACKAGE_HEADER = "当前设计包如下：";
    public static final String REFERENCES_HEADER =
            "以下为当前设计直接引用的外部类型最新已定稿版本（仅供只读参考，不要放进输出的设计包 JSON 中）：";
    public static final String EMPTY_REFERENCES_LINE =
            "当前设计未直接引用已有定稿版本的外部类型（外部已定稿类型参考为空）。";
    public static final String USER_REQUEST_LINE = "我的要求：（在这里写下你想让 AI 做什么）";

    private static final class Holder {
        private static final String INSTRUCTIONS_TEXT = loadInstructions(INSTRUCTIONS_CLASSPATH_RESOURCE);
    }

    private AiPackBuilder() {
    }

    public static String instructionsText() {
        return Holder.INSTRUCTIONS_TEXT;
    }

    public static String build(ExportResult exportResult) {
        Objects.requireNonNull(exportResult, "exportResult");
        String pkgJson = TypePackageWriter.write(exportResult.designPackage()).stripTrailing();

        StringBuilder sb = new StringBuilder(Holder.INSTRUCTIONS_TEXT.length() + pkgJson.length() + 512);
        sb.append(Holder.INSTRUCTIONS_TEXT).append("\n\n");
        sb.append(CURRENT_PACKAGE_HEADER).append("\n\n");
        sb.append("```json\n").append(pkgJson).append("\n```\n\n");

        List<ReferencedTypeVersion> refs = exportResult.references();
        if (!refs.isEmpty()) {
            String refsJson = writeReferencesJson(refs).stripTrailing();
            sb.append(REFERENCES_HEADER).append("\n\n");
            sb.append("```json\n").append(refsJson).append("\n```\n\n");
        } else {
            sb.append(EMPTY_REFERENCES_LINE).append("\n\n");
        }
        sb.append(USER_REQUEST_LINE).append('\n');
        return sb.toString();
    }

    public static String writeReferencesJson(List<ReferencedTypeVersion> refs) {
        Objects.requireNonNull(refs, "refs");
        CanonicalJsonPrinter.Writer w = CanonicalJsonPrinter.newWriter();
        w.beginArray();
        for (ReferencedTypeVersion ref : refs) {
            TypePackageWriter.writeReferencedTypeObject(w, ref.version(), ref.definition());
        }
        w.endArray();
        return w.finishWithNewline();
    }

    static String loadInstructions(String resourcePath) {
        try (InputStream in = AiPackBuilder.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IllegalStateException("类路径中找不到外部模型说明文字文件: " + resourcePath);
            }
            String raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return raw.replace("\r\n", "\n").stripTrailing();
        } catch (IOException ex) {
            throw new IllegalStateException("读取外部模型说明文字文件失败: " + resourcePath, ex);
        }
    }
}
