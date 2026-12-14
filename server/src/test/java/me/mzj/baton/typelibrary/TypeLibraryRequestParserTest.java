package me.mzj.baton.typelibrary;

import me.mzj.baton.lang.model.LibraryInputReader;
import me.mzj.baton.lang.model.ModelErrorCode;
import me.mzj.baton.lang.model.ModelFormatException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link TypeLibraryRequestParser#ensureObjectWithAllowedKeys} 与 {@link LibraryInputReader#readFinalizeDesign}
 * 结构判定一致性测试：对只含允许键（{@code design}）的各类边界请求体，两边是否报 {@code FORMAT_STRUCTURE_INVALID} 必须逐个一致。
 */
class TypeLibraryRequestParserTest {

    @Test
    void ensureObjectWithAllowedKeysMatchesLibraryInputReaderStructureDecisionOnBoundaryPayloads() {
        List<String> payloads = List.of(
                // 正常对象与空对象
                "{}",
                "{\"design\": \"甲\"}",
                "{\"design\": null}",
                "{\"design\": true}",
                "{\"design\": false}",
                "{\"design\": []}",
                "{\"design\": {}}",
                "{\"design\": [1, \"a\", {\"nested\": [true, null]}]}",
                // 溢出浮点（不报 FORMAT_STRUCTURE_INVALID）
                "{\"design\": 1e400}",
                "{\"design\": -1e400}",
                "{\"design\": 9.999e9999}",
                "{\"design\": [1e400, -1e999]}",
                "{\"design\": {\"inner\": 1e500}}",
                // -0 与超长整数（不报 FORMAT_STRUCTURE_INVALID）
                "{\"design\": -0}",
                "{\"design\": -0.0}",
                "{\"design\": [-0, -0.0]}",
                "{\"design\": 99999999999999999999999999999999999999999999999999}",
                "{\"design\": -99999999999999999999999999999999999999999999999999}",
                // 截断
                "",
                "   ",
                "{",
                "{\"design\"",
                "{\"design\":",
                "{\"design\": \"甲\"",
                "{\"design\": [1, 2",
                "{\"design\": {\"a\": 1",
                // 顶层与嵌套对象里的重复键
                "{\"design\": \"甲\", \"design\": \"乙\"}",
                "{\"design\": {\"dup\": 1, \"dup\": 2}}",
                "{\"design\": [{\"nested\": {\"k\": 1, \"k\": 2}}]}",
                // 非法数值、非法转义、未转义控制字符
                "{\"design\": 01}",
                "{\"design\": 1.}",
                "{\"design\": .5}",
                "{\"design\": 1e+}",
                "{\"design\": NaN}",
                "{\"design\": Infinity}",
                "{\"design\": \"\\u123Z\"}",
                "{\"design\": \"\\x\"}",
                "{\"design\": \"a\tb\"}",
                // 根元素后的多余内容
                "{\"design\": \"甲\"} 123",
                "{\"design\": \"甲\"}{}",
                "{\"design\": \"甲\"} null",
                "{} []",
                // 根不是对象
                "[]",
                "[1, 2]",
                "123",
                "1e400",
                "-0",
                "\"甲\"",
                "true",
                "false",
                "null"
        );

        for (String payload : payloads) {
            boolean parserStructureInvalid = throwsStructureInvalid(() ->
                    TypeLibraryRequestParser.ensureObjectWithAllowedKeys(payload, Set.of("design")));
            boolean readerStructureInvalid = throwsStructureInvalid(() ->
                    LibraryInputReader.readFinalizeDesign(payload));
            assertThat(parserStructureInvalid)
                    .as("请求体结构判定不一致: " + payload)
                    .isEqualTo(readerStructureInvalid);
        }
    }

    private static boolean throwsStructureInvalid(Runnable action) {
        try {
            action.run();
            return false;
        } catch (ModelFormatException ex) {
            return ex.code() == ModelErrorCode.FORMAT_STRUCTURE_INVALID;
        }
    }
}
