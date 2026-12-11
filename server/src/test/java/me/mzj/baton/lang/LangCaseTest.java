package me.mzj.baton.lang;

import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.DefaultCapabilities;
import org.junit.jupiter.api.DynamicContainer;
import org.junit.jupiter.api.DynamicNode;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.opentest4j.AssertionFailedError;

import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 语言内核用例运行入口（JUnit 5 动态测试）。
 * 要跑的用例组统一从产品默认能力注册表同源获取。
 */
class LangCaseTest {

    private final CaseRunner runner = CaseRunner.createDefault();

    @TestFactory
    Stream<DynamicNode> registeredCaseGroups() {
        return DefaultCapabilities.registry().registeredCaseGroups()
                .stream()
                .map(this::buildGroupContainer);
    }

    private DynamicContainer buildGroupContainer(String groupName) {
        String resourcePath = "/lang/" + groupName + ".json";
        CaseGroupFile groupFile;
        try (InputStream in = LangCaseTest.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IllegalStateException("找不到已登记的用例文件: classpath:" + resourcePath);
            }
            groupFile = CaseFileReader.read(in);
        } catch (IOException ex) {
            throw new IllegalStateException("读取用例文件失败: classpath:" + resourcePath, ex);
        }

        Map<String, CaseGroupFile.CaseItem> groupCasesById = new LinkedHashMap<>();
        for (CaseGroupFile.CaseItem item : groupFile.cases()) {
            groupCasesById.put(item.id(), item);
        }

        Stream<DynamicTest> tests = groupFile.cases().stream().map(item ->
                DynamicTest.dynamicTest(item.id() + " " + item.title(), () -> {
                    CaseRunner.CaseRunResult result = runner.runCase(item, groupCasesById);
                    if (!result.passed()) {
                        String msg = String.format(
                                "[%s] %s (%s) — %s%n期望:%n%s%n实际:%n%s",
                                result.caseId(),
                                result.title(),
                                result.capability(),
                                result.failureReason(),
                                result.expectedDisplay(),
                                result.actualDisplay()
                        );
                        throw new AssertionFailedError(msg, result.expectedDisplay(), result.actualDisplay());
                    }
                })
        );
        return DynamicContainer.dynamicContainer(
                groupFile.group() + " " + groupFile.title(),
                tests
        );
    }
}
