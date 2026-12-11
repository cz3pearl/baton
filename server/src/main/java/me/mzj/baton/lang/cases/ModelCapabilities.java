package me.mzj.baton.lang.cases;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.CapabilityInputException;
import me.mzj.baton.lang.capability.CapabilityLayer;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.capability.ExpectationResolver;
import me.mzj.baton.lang.capability.InputFormat;
import me.mzj.baton.lang.capability.RegisteredCapability;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.model.CatalogEntry;
import me.mzj.baton.lang.model.DuplicateTypeException;
import me.mzj.baton.lang.model.InMemoryTypeCatalog;
import me.mzj.baton.lang.model.ModelErrorCode;
import me.mzj.baton.lang.model.ModelFormatException;
import me.mzj.baton.lang.model.TypePackage;
import me.mzj.baton.lang.model.TypePackageReader;
import me.mzj.baton.lang.model.TypePackageWriter;

import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * 定义模型两个能力的 JSON 适配与期望解析（对应 docs/tests/README.md 第三节第 3 小节）：
 * {@code model.roundtrip}、{@code model.catalog_lookup}。
 */
public final class ModelCapabilities {

    public static final String MODEL_ROUNDTRIP = "model.roundtrip";
    public static final String MODEL_CATALOG_LOOKUP = "model.catalog_lookup";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private ModelCapabilities() {
    }

    public static void registerAll(CapabilityRegistry.Builder builder) {
        builder.register(new RegisteredCapability(
                CapabilityLayer.MODEL_AND_CHECK,
                MODEL_ROUNDTRIP,
                "定义读写往返",
                InputFormat.JSON,
                "见 docs/tests/README.md 三、3 定义模型（返回 {\"text\": 规范写法文本}，或 FORMAT_* 错误码）",
                List.of("TC-MODEL"),
                (in, ctx) -> runRoundtrip(in),
                null,
                ModelCapabilities::resolveRoundtripExpectation
        ));

        builder.register(new RegisteredCapability(
                CapabilityLayer.MODEL_AND_CHECK,
                MODEL_CATALOG_LOOKUP,
                "内存类型目录查找",
                InputFormat.JSON,
                "见 docs/tests/README.md 三、3 定义模型（返回 {\"status\": \"内置\"或\"草稿\"}，或 TYPE_INVALID / TYPE_NOT_FOUND）",
                List.of("TC-MODEL"),
                (in, ctx) -> runCatalogLookup(in),
                null
        ));
    }

    private static JsonNode runRoundtrip(JsonNode input) {
        byte[] rawBytes = extractRoundtripInputBytes(input);
        try {
            TypePackage pkg = TypePackageReader.read(rawBytes);
            String written = TypePackageWriter.write(pkg);
            ObjectNode ok = NF.objectNode();
            ok.put("text", written);
            return okEnvelope(ok);
        } catch (ModelFormatException ex) {
            return errorEnvelope(ex.code().name());
        }
    }

    private static byte[] extractRoundtripInputBytes(JsonNode input) {
        validateRoundtripEnvelope(input);
        if (input.has("sample")) {
            return SampleFiles.readSampleBytes(input.get("sample").textValue());
        }
        if (input.has("text")) {
            return input.get("text").textValue().getBytes(StandardCharsets.UTF_8);
        }
        String printed = CanonicalJsonPrinter.printJsonNode(input.get("package"));
        return printed.getBytes(StandardCharsets.UTF_8);
    }

    public static String extractRoundtripInputText(JsonNode input) {
        validateRoundtripEnvelope(input);
        if (input.has("sample")) {
            return SampleFiles.readSampleTextUtf8(input.get("sample").textValue());
        }
        if (input.has("text")) {
            return input.get("text").textValue();
        }
        return CanonicalJsonPrinter.printJsonNode(input.get("package"));
    }

    private static void validateRoundtripEnvelope(JsonNode input) {
        if (input == null || !input.isObject()) {
            throw new CapabilityInputException("model.roundtrip 的输入必须是包含 sample、package 或 text 之一的 JSON 对象");
        }
        int modeCount = 0;
        Iterator<String> fields = input.fieldNames();
        while (fields.hasNext()) {
            String key = fields.next();
            switch (key) {
                case "sample" -> {
                    modeCount++;
                    JsonNode s = input.get("sample");
                    if (s == null || !s.isTextual()) {
                        throw new CapabilityInputException("model.roundtrip 的 sample 字段必须是文件名字符串");
                    }
                }
                case "text" -> {
                    modeCount++;
                    JsonNode t = input.get("text");
                    if (t == null || !t.isTextual()) {
                        throw new CapabilityInputException("model.roundtrip 的 text 字段必须是字符串");
                    }
                }
                case "package" -> modeCount++;
                default -> throw new CapabilityInputException(
                        "model.roundtrip 输入包含未知字段: " + key + "（仅允许 sample、package 或 text）"
                );
            }
        }
        if (modeCount != 1) {
            throw new CapabilityInputException("model.roundtrip 的输入必须且只能指定 sample、package 或 text 之一");
        }
    }

    private static ExpectationResolver.ResolvedExpectation resolveRoundtripExpectation(
            String currentCaseId,
            JsonNode currentInput,
            JsonNode rawExpect,
            Function<String, Optional<JsonNode>> siblingInputLookup
    ) {
        if (rawExpect == null || !rawExpect.isObject()) {
            return new ExpectationResolver.ResolvedExpectation(
                    rawExpect == null ? NF.nullNode() : rawExpect,
                    null,
                    null
            );
        }
        JsonNode okNode = rawExpect.get("ok");
        if (okNode == null || !okNode.isObject() || okNode.size() != 1 || !okNode.has("text_of")) {
            return new ExpectationResolver.ResolvedExpectation(rawExpect, null, null);
        }
        JsonNode refNode = okNode.get("text_of");
        if (refNode == null || !refNode.isTextual() || refNode.textValue().isBlank()) {
            throw new IllegalArgumentException("用例 " + currentCaseId + " 的 text_of 必须是非空字符串");
        }
        String targetRef = refNode.textValue();
        JsonNode targetInput;
        if ("input".equals(targetRef)) {
            targetInput = currentInput;
        } else {
            targetInput = siblingInputLookup.apply(targetRef)
                    .orElseThrow(() -> new IllegalStateException(
                            "用例 " + currentCaseId + " 的 text_of 引用了同一用例组中不存在的用例编号: " + targetRef
                    ));
        }

        String expectedText = extractRoundtripInputText(targetInput);
        ObjectNode expectedResponse = okEnvelope(NF.objectNode().put("text", expectedText));
        Function<JsonNode, String> actualFormatter = actual -> {
            if (actual != null
                    && actual.isObject()
                    && actual.size() == 1
                    && actual.has("ok")
                    && actual.get("ok").isObject()
                    && actual.get("ok").has("text")
                    && actual.get("ok").get("text").isTextual()) {
                return actual.get("ok").get("text").textValue();
            }
            return JsonResultComparator.formatJson(actual);
        };
        return new ExpectationResolver.ResolvedExpectation(expectedResponse, expectedText, actualFormatter);
    }

    private static JsonNode runCatalogLookup(JsonNode input) {
        if (input == null || !input.isObject()) {
            throw new CapabilityInputException("model.catalog_lookup 的输入必须是包含 load 与 name 的 JSON 对象");
        }
        Iterator<String> fields = input.fieldNames();
        while (fields.hasNext()) {
            String key = fields.next();
            if (!"load".equals(key) && !"name".equals(key)) {
                throw new CapabilityInputException(
                        "model.catalog_lookup 输入包含未知字段: " + key + "（仅允许 load 与 name）"
                );
            }
        }
        JsonNode loadNode = input.get("load");
        if (loadNode == null || !loadNode.isArray()) {
            throw new CapabilityInputException("model.catalog_lookup 输入缺少字符串数组字段 load");
        }
        JsonNode nameNode = input.get("name");
        if (nameNode == null || !nameNode.isTextual()) {
            throw new CapabilityInputException("model.catalog_lookup 输入缺少字符串字段 name");
        }

        InMemoryTypeCatalog catalog = InMemoryTypeCatalog.empty();
        for (JsonNode fileNode : loadNode) {
            if (fileNode == null || !fileNode.isTextual()) {
                throw new CapabilityInputException("model.catalog_lookup 的 load 数组元素必须是文件名字符串");
            }
            String fileName = fileNode.textValue();
            byte[] bytes = SampleFiles.readSampleBytes(fileName);
            TypePackage pkg;
            try {
                pkg = TypePackageReader.read(bytes);
            } catch (ModelFormatException ex) {
                throw new CapabilityInputException(
                        "load 中的样例文件格式不合法 (" + fileName + "): " + ex.code().name(),
                        ex
                );
            }
            try {
                catalog.loadPackage(pkg);
            } catch (DuplicateTypeException ex) {
                throw new CapabilityInputException("load 中的文件出现重名类型: " + ex.getMessage(), ex);
            }
        }

        try {
            Optional<CatalogEntry> found = catalog.findByName(nameNode.textValue());
            if (found.isEmpty()) {
                return errorEnvelope(ModelErrorCode.TYPE_NOT_FOUND.name());
            }
            ObjectNode ok = NF.objectNode();
            ok.put("status", found.get().status().label());
            return okEnvelope(ok);
        } catch (ModelFormatException ex) {
            return errorEnvelope(ex.code().name());
        }
    }

    private static ObjectNode okEnvelope(JsonNode payload) {
        ObjectNode root = NF.objectNode();
        root.set("ok", payload);
        return root;
    }

    private static ObjectNode errorEnvelope(String code) {
        ObjectNode root = NF.objectNode();
        root.put("error", code);
        return root;
    }
}
