package me.mzj.baton.lang.cases;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/**
 * baton-cases/1 用例文件读取器。接受输入流或文件路径，不绑定 classpath。
 */
public final class CaseFileReader {

    public static final String EXPECTED_FORMAT = "baton-cases/1";

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)
            .configure(JsonParser.Feature.STRICT_DUPLICATE_DETECTION, true);

    private CaseFileReader() {
    }

    public static CaseGroupFile read(Path path) throws IOException {
        Objects.requireNonNull(path, "path");
        try (InputStream in = Files.newInputStream(path)) {
            return read(in);
        }
    }

    public static CaseGroupFile read(InputStream inputStream) throws IOException {
        Objects.requireNonNull(inputStream, "inputStream");
        CaseGroupFile groupFile = MAPPER.readValue(inputStream, CaseGroupFile.class);
        validate(groupFile);
        return groupFile;
    }

    private static void validate(CaseGroupFile groupFile) {
        if (groupFile == null || !EXPECTED_FORMAT.equals(groupFile.format())) {
            throw new IllegalArgumentException(
                    "不支持的用例文件格式: " + (groupFile == null ? "null" : groupFile.format())
            );
        }
        if (groupFile.group() == null || groupFile.group().isBlank()) {
            throw new IllegalArgumentException("用例文件缺少 group");
        }
        if (groupFile.cases().isEmpty()) {
            throw new IllegalArgumentException("用例组 " + groupFile.group() + " 不包含任何用例");
        }
        for (CaseGroupFile.CaseItem item : groupFile.cases()) {
            if (item.id() == null || item.id().isBlank()) {
                throw new IllegalArgumentException("用例组 " + groupFile.group() + " 存在缺少 id 的用例");
            }
            if (item.capability() == null || item.capability().isBlank()) {
                throw new IllegalArgumentException("用例 " + item.id() + " 缺少 capability");
            }
            JsonNode expect = item.expect();
            if (expect == null || !expect.isObject() || expect.size() != 1
                    || (expect.get("ok") == null && expect.get("error") == null)) {
                throw new IllegalArgumentException("用例 " + item.id() + " 的 expect 必须且只能包含 ok 或 error 之一");
            }
        }
    }
}
