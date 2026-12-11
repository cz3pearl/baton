package me.mzj.baton.lang.cases;

import me.mzj.baton.lang.capability.CapabilityInputException;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 交换格式样例文件定位与安全读取工具：
 * <ul>
 *   <li>从工作目录逐级向上查找包含 {@code docs/design/types/} 的仓库根目录；</li>
 *   <li>严格只接受纯文件名（禁止路径分隔符与 {@code ..}），只在 {@code docs/design/types/} 下查找；</li>
 *   <li>文件名不合法或文件不存在时抛 {@link CapabilityInputException}（手动试验报输入不合法，用例运行报运行异常）。</li>
 * </ul>
 */
public final class SampleFiles {

    private static final Path RELATIVE_SAMPLES_DIR = Path.of("docs", "design", "types");

    private SampleFiles() {
    }

    public static Path locateSamplesDirectory() {
        return locateSamplesDirectory(Path.of("").toAbsolutePath().normalize());
    }

    public static Path locateSamplesDirectory(Path startDir) {
        if (startDir == null) {
            throw new IllegalArgumentException("startDir 不能为空");
        }
        Path current = startDir.toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve(RELATIVE_SAMPLES_DIR);
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("从工作目录向上找不到样例目录 docs/design/types（起始目录: " + startDir + "）");
    }

    public static Path resolveSampleFile(String fileName) {
        return resolveSampleFile(locateSamplesDirectory(), fileName);
    }

    public static Path resolveSampleFile(Path samplesDir, String fileName) {
        if (fileName == null || fileName.isBlank()) {
            throw new CapabilityInputException("样例文件名不能为空");
        }
        if (fileName.indexOf('/') >= 0
                || fileName.indexOf('\\') >= 0
                || ".".equals(fileName)
                || fileName.contains("..")) {
            throw new CapabilityInputException("非法的样例文件名（只允许纯文件名，禁止路径分隔符或 ..）: " + fileName);
        }
        Path normalizedDir = samplesDir.toAbsolutePath().normalize();
        Path resolved = normalizedDir.resolve(fileName).normalize();
        if (!normalizedDir.equals(resolved.getParent())) {
            throw new CapabilityInputException("非法的样例文件名（超出 docs/design/types 目录）: " + fileName);
        }
        if (!Files.isRegularFile(resolved)) {
            throw new CapabilityInputException("找不到样例文件: " + fileName + "（目录: " + normalizedDir + "）");
        }
        return resolved;
    }

    public static byte[] readSampleBytes(String fileName) {
        Path file = resolveSampleFile(fileName);
        try {
            return Files.readAllBytes(file);
        } catch (IOException ex) {
            throw new IllegalStateException("读取样例文件失败: " + file, ex);
        }
    }

    public static String readSampleTextUtf8(String fileName) {
        byte[] bytes = readSampleBytes(fileName);
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException ex) {
            throw new IllegalStateException("样例文件不是合法的 UTF-8 文本: " + fileName, ex);
        }
    }
}
