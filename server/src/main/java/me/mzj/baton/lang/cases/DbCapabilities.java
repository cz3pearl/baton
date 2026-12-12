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
import me.mzj.baton.lang.db.DbAccessException;
import me.mzj.baton.lang.db.DbConstraintClassifier;
import me.mzj.baton.lang.db.DbStorageException;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.model.CatalogEntry;
import me.mzj.baton.lang.model.FinalizedEntryReader;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;
import me.mzj.baton.lang.model.FinalizedEntryWriter;
import me.mzj.baton.lang.model.LanguageVersion;
import me.mzj.baton.lang.model.ModelErrorCode;
import me.mzj.baton.lang.model.ModelFormatException;
import me.mzj.baton.lang.model.PackageKind;
import me.mzj.baton.lang.model.TypePackage;
import me.mzj.baton.lang.model.TypePackageReader;
import me.mzj.baton.lang.model.TypePackageWriter;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * 类型库第 4 层存储与查找能力的 JSON 适配（对应 {@code docs/tests/README.md} 第三节第 5 小节）：
 * {@code db.roundtrip}、{@code db.lookup}。
 * <p>
 * 支持传入自定义 {@link SandboxDatabaseProvider}：默认每次新建独立 H2 内存沙盒库；
 * {@code @Tag("mysql")} 测试注入清空重建的临时 MySQL 库，共用同一条 {@link CaseRunner} 能力与期望比对路径。
 */
public final class DbCapabilities {

    public static final String DB_ROUNDTRIP = "db.roundtrip";
    public static final String DB_LOOKUP = "db.lookup";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;
    private static final Set<String> ROUNDTRIP_ALLOWED_KEYS = Set.of("sample", "package", "text", "finalized");
    private static final Set<String> LOOKUP_ALLOWED_KEYS = Set.of("name", "design", "designs", "finalized");

    public interface SandboxSession extends AutoCloseable {
        DataSource dataSource();

        @Override
        void close() throws SQLException;
    }

    @FunctionalInterface
    public interface SandboxDatabaseProvider {
        SandboxSession open(boolean seedBuiltins) throws SQLException;
    }

    private DbCapabilities() {
    }

    public static void registerAll(CapabilityRegistry.Builder builder) {
        registerAll(builder, H2SandboxDatabase::open);
    }

    public static void registerAll(CapabilityRegistry.Builder builder, SandboxDatabaseProvider sandboxProvider) {
        Objects.requireNonNull(builder, "builder");
        Objects.requireNonNull(sandboxProvider, "sandboxProvider");

        builder.register(new RegisteredCapability(
                CapabilityLayer.TYPE_LIBRARY,
                DB_ROUNDTRIP,
                "类型库存储往返",
                InputFormat.JSON,
                "见 docs/tests/README.md 三、5 存储（返回 {\"text\": 库表外键还原后的规范写法文本}，或 FORMAT_* / REFERENCE_UNRESOLVED / STORAGE_CONFLICT）",
                List.of("TC-DB"),
                (in, ctx) -> runRoundtrip(in, sandboxProvider),
                null,
                DbCapabilities::resolveRoundtripExpectation
        ));

        builder.register(new RegisteredCapability(
                CapabilityLayer.TYPE_LIBRARY,
                DB_LOOKUP,
                "数据库类型目录查找",
                InputFormat.JSON,
                "见 docs/tests/README.md 三、5 存储（返回内置/草稿/已定稿状态与名称，或 TYPE_INVALID / TYPE_NOT_FOUND）",
                List.of("TC-DB"),
                (in, ctx) -> runLookup(in, sandboxProvider),
                null
        ));
    }

    private static JsonNode runRoundtrip(JsonNode input, SandboxDatabaseProvider sandboxProvider) {
        try {
            // 第 1 步：顶层输入对象的四步格式检查，以及包与全部 finalized 条目的格式检查（查完整个输入）
            if (input == null || !input.isObject() || input.isEmpty()) {
                return errorEnvelope(ModelErrorCode.FORMAT_STRUCTURE_INVALID.name());
            }
            for (Map.Entry<String, JsonNode> entry : input.properties()) {
                JsonNode val = entry.getValue();
                if (val == null || val.isNull()
                        || (val.isArray() && val.isEmpty())
                        || (val.isObject() && val.isEmpty())) {
                    return errorEnvelope(ModelErrorCode.FORMAT_STRUCTURE_INVALID.name());
                }
            }
            if (input.has("package") && !input.get("package").isObject()) {
                return errorEnvelope(ModelErrorCode.FORMAT_STRUCTURE_INVALID.name());
            }
            if (input.has("finalized") && !input.get("finalized").isArray()) {
                return errorEnvelope(ModelErrorCode.FORMAT_STRUCTURE_INVALID.name());
            }

            Iterator<String> fieldNames = input.fieldNames();
            while (fieldNames.hasNext()) {
                String k = fieldNames.next();
                if (!ROUNDTRIP_ALLOWED_KEYS.contains(k)) {
                    return errorEnvelope(ModelErrorCode.FORMAT_KEY_UNKNOWN.name());
                }
            }

            int pkgSourceCount = (input.has("sample") ? 1 : 0)
                    + (input.has("package") ? 1 : 0)
                    + (input.has("text") ? 1 : 0);
            if (pkgSourceCount > 1) {
                return errorEnvelope(ModelErrorCode.FORMAT_STRUCTURE_INVALID.name());
            }

            if (pkgSourceCount == 1) {
                byte[] rawPkgBytes = extractPackageBytesForRoundtrip(input);
                TypePackage pkg = TypePackageReader.read(rawPkgBytes);

                if (pkg.packageKind() == PackageKind.BUILTIN) {
                    if (input.has("finalized")) {
                        return errorEnvelope(ModelErrorCode.FORMAT_STRUCTURE_INVALID.name());
                    }
                    try (SandboxSession session = openSession(sandboxProvider, false)) {
                        JdbcTypeCatalog catalog = new JdbcTypeCatalog(session.dataSource());
                        catalog.storeBuiltinPackage(pkg);
                        TypePackage restored = catalog.readBuiltinPackage();
                        return okEnvelope(NF.objectNode().put("text", TypePackageWriter.write(restored)));
                    }
                }

                List<FinalizedEntrySpec> finalizedSpecs = input.has("finalized")
                        ? parseFinalizedArray(input.get("finalized"), false)
                        : List.of();
                try (SandboxSession session = openSession(sandboxProvider, true)) {
                    JdbcTypeCatalog catalog = new JdbcTypeCatalog(session.dataSource());
                    long designId = catalog.storeFinalizedAndDesignPackage(finalizedSpecs, pkg);
                    TypePackage restored = catalog.readDesignPackage(designId);
                    return okEnvelope(NF.objectNode().put("text", TypePackageWriter.write(restored)));
                }
            }

            // 单独已定稿版本往返 {"finalized": [...]}（upgrade_reason 必填）
            List<FinalizedEntrySpec> finalizedSpecs = parseFinalizedArray(input.get("finalized"), true);
            try (SandboxSession session = openSession(sandboxProvider, true)) {
                JdbcTypeCatalog catalog = new JdbcTypeCatalog(session.dataSource());
                List<Long> versionIds = catalog.storeFinalizedEntries(
                        finalizedSpecs,
                        LanguageVersion.CURRENT.format()
                );
                List<FinalizedEntrySpec> restored = catalog.readFinalizedEntrySpecs(versionIds);
                return okEnvelope(NF.objectNode().put("text", FinalizedEntryWriter.writeEntries(restored)));
            }
        } catch (ModelFormatException ex) {
            return errorEnvelope(ex.code().name());
        } catch (DbStorageException ex) {
            return errorEnvelope(ex.code().name());
        } catch (SQLException ex) {
            throw new DbAccessException("关闭或准备沙盒数据库失败: " + ex.getMessage(), ex);
        }
    }

    private static byte[] extractPackageBytesForRoundtrip(JsonNode input) {
        if (input.has("sample")) {
            JsonNode s = input.get("sample");
            if (!s.isTextual()) {
                throw new ModelFormatException(ModelErrorCode.FORMAT_VALUE_INVALID, "sample 必须是文件名字符串");
            }
            return SampleFiles.readSampleBytes(s.textValue());
        }
        if (input.has("text")) {
            JsonNode t = input.get("text");
            if (!t.isTextual()) {
                throw new ModelFormatException(ModelErrorCode.FORMAT_VALUE_INVALID, "text 必须是字符串");
            }
            return t.textValue().getBytes(StandardCharsets.UTF_8);
        }
        return CanonicalJsonPrinter.printJsonNode(input.get("package")).getBytes(StandardCharsets.UTF_8);
    }

    private static List<FinalizedEntrySpec> parseFinalizedArray(
            JsonNode finArray,
            boolean requireUpgradeReason
    ) {
        List<FinalizedEntrySpec> specs = new ArrayList<>(finArray.size());
        for (JsonNode elem : finArray) {
            String elemText = CanonicalJsonPrinter.printJsonNode(elem);
            specs.add(FinalizedEntryReader.readEntry(elemText, requireUpgradeReason));
        }
        return List.copyOf(specs);
    }

    private static JsonNode runLookup(JsonNode input, SandboxDatabaseProvider sandboxProvider) {
        if (input == null || !input.isObject()) {
            throw new CapabilityInputException("db.lookup 的输入必须是 JSON 对象");
        }
        Iterator<String> fields = input.fieldNames();
        while (fields.hasNext()) {
            String key = fields.next();
            if (!LOOKUP_ALLOWED_KEYS.contains(key)) {
                throw new CapabilityInputException(
                        "db.lookup 输入包含未知字段: " + key + "（仅允许 name、design、designs、finalized）"
                );
            }
        }

        String designName = null;
        if (input.has("design")) {
            JsonNode designNode = input.get("design");
            if (designNode == null || !designNode.isTextual()) {
                throw new CapabilityInputException("db.lookup 的 design 字段必须是字符串");
            }
            designName = designNode.textValue();
        }

        List<FinalizedEntrySpec> finalizedSpecs = List.of();
        if (input.has("finalized")) {
            JsonNode finNode = input.get("finalized");
            if (finNode == null || !finNode.isArray()) {
                throw new CapabilityInputException("db.lookup 的 finalized 字段必须是 JSON 数组");
            }
            List<FinalizedEntrySpec> parsed = new ArrayList<>(finNode.size());
            for (int i = 0; i < finNode.size(); i++) {
                JsonNode elem = finNode.get(i);
                if (elem == null || !elem.isObject()) {
                    throw new CapabilityInputException("db.lookup 的 finalized[" + i + "] 必须是 JSON 对象");
                }
                String elemText = CanonicalJsonPrinter.printJsonNode(elem);
                try {
                    parsed.add(FinalizedEntryReader.readEntry(elemText, false));
                } catch (ModelFormatException ex) {
                    throw new CapabilityInputException(
                            "db.lookup 预置 finalized[" + i + "] 格式不合法 (" + ex.code().name() + "): "
                                    + ex.getMessage(),
                            ex
                    );
                }
            }
            finalizedSpecs = List.copyOf(parsed);
        }

        List<TypePackage> designPackages = List.of();
        if (input.has("designs")) {
            JsonNode designsNode = input.get("designs");
            if (designsNode == null || !designsNode.isArray()) {
                throw new CapabilityInputException("db.lookup 的 designs 字段必须是 JSON 数组");
            }
            List<TypePackage> parsed = new ArrayList<>(designsNode.size());
            for (int i = 0; i < designsNode.size(); i++) {
                JsonNode elem = designsNode.get(i);
                if (elem == null || !elem.isObject()) {
                    throw new CapabilityInputException("db.lookup 的 designs[" + i + "] 必须是 JSON 对象");
                }
                byte[] pkgBytes = CanonicalJsonPrinter.printJsonNode(elem).getBytes(StandardCharsets.UTF_8);
                TypePackage pkg;
                try {
                    pkg = TypePackageReader.read(pkgBytes);
                } catch (ModelFormatException ex) {
                    throw new CapabilityInputException(
                            "db.lookup 预置 designs[" + i + "] 格式不合法 (" + ex.code().name() + "): "
                                    + ex.getMessage(),
                            ex
                    );
                }
                if (pkg.packageKind() != PackageKind.DESIGN) {
                    throw new CapabilityInputException("db.lookup 的 designs[" + i + "] 必须是设计包");
                }
                parsed.add(pkg);
            }
            designPackages = List.copyOf(parsed);
        }

        try (SandboxSession session = openSession(sandboxProvider, true)) {
            JdbcTypeCatalog catalog = new JdbcTypeCatalog(session.dataSource());
            populateLookupPreState(catalog, finalizedSpecs, designPackages);

            JsonNode nameNode = input.get("name");
            if (nameNode == null || !nameNode.isTextual()) {
                return errorEnvelope(ModelErrorCode.TYPE_INVALID.name());
            }

            try {
                Optional<CatalogEntry> found = catalog.findByName(nameNode.textValue(), designName);
                if (found.isEmpty()) {
                    return errorEnvelope(ModelErrorCode.TYPE_NOT_FOUND.name());
                }
                return okEnvelope(formatLookupHit(found.get()));
            } catch (ModelFormatException ex) {
                return errorEnvelope(ex.code().name());
            }
        } catch (SQLException ex) {
            throw new DbAccessException("关闭或准备沙盒数据库失败: " + ex.getMessage(), ex);
        }
    }

    private static void populateLookupPreState(
            JdbcTypeCatalog catalog,
            List<FinalizedEntrySpec> finalizedSpecs,
            List<TypePackage> designPackages
    ) {
        try {
            if (!finalizedSpecs.isEmpty()) {
                catalog.storeFinalizedEntries(finalizedSpecs, LanguageVersion.CURRENT.format());
            }
            for (TypePackage designPkg : designPackages) {
                catalog.storeDesignPackage(designPkg);
            }
        } catch (ModelFormatException | DbStorageException ex) {
            throw new CapabilityInputException("db.lookup 预置数据无法存入类型库: " + ex.getMessage(), ex);
        } catch (DbAccessException ex) {
            Optional<String> constraintName = DbConstraintClassifier.extractConstraintName(ex.sqlException());
            if (constraintName.isPresent()) {
                throw new CapabilityInputException(
                        "db.lookup 预置数据违反数据库约束 (" + constraintName.get() + "): " + ex.getMessage(),
                        ex
                );
            }
            throw ex;
        }
    }

    private static ObjectNode formatLookupHit(CatalogEntry entry) {
        ObjectNode ok = NF.objectNode();
        switch (entry) {
            case CatalogEntry.BuiltinEntry b -> {
                ok.put("status", b.status().label());
                ok.put("name", b.name());
            }
            case CatalogEntry.DraftEntry d -> {
                ok.put("status", d.status().label());
                ok.put("design", d.designName());
                ok.put("name", d.name());
            }
            case CatalogEntry.FinalizedEntry f -> {
                ok.put("status", f.status().label());
                ok.put("version", f.version());
                ok.put("name", f.name());
                ok.put("deprecated", f.deprecated());
            }
        }
        return ok;
    }

    private static SandboxSession openSession(
            SandboxDatabaseProvider provider,
            boolean seedBuiltins
    ) throws SQLException {
        return provider.open(seedBuiltins);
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

        String expectedText = extractExpectedRoundtripText(targetInput);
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

    private static String extractExpectedRoundtripText(JsonNode input) {
        if (input == null || !input.isObject()) {
            throw new IllegalArgumentException("db.roundtrip 的 text_of 目标输入必须是 JSON 对象");
        }
        if (input.has("sample")) {
            return SampleFiles.readSampleTextUtf8(input.get("sample").textValue());
        }
        if (input.has("text")) {
            return input.get("text").textValue();
        }
        if (input.has("package")) {
            return CanonicalJsonPrinter.printJsonNode(input.get("package"));
        }
        if (input.has("finalized")) {
            return CanonicalJsonPrinter.printJsonNode(input.get("finalized"));
        }
        throw new IllegalArgumentException("db.roundtrip 的 text_of 目标输入缺少包或 finalized 字段");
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
