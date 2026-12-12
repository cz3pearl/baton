package me.mzj.baton.lang.cases;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.capability.CapabilityInputException;
import me.mzj.baton.lang.capability.CapabilityLayer;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.capability.InputFormat;
import me.mzj.baton.lang.capability.RegisteredCapability;
import me.mzj.baton.lang.capability.TrialDiagnosticsProvider;
import me.mzj.baton.lang.capability.TrialDiagnosticsProvider.DiagnosticItem;
import me.mzj.baton.lang.capability.TrialDiagnosticsProvider.TrialDiagnostics;
import me.mzj.baton.lang.check.CheckError;
import me.mzj.baton.lang.check.CheckResult;
import me.mzj.baton.lang.check.StaticChecker;
import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.model.ArgumentDef;
import me.mzj.baton.lang.model.CanonicalJsonPrinter;
import me.mzj.baton.lang.model.CatalogEntry;
import me.mzj.baton.lang.model.CheckDef;
import me.mzj.baton.lang.model.CheckForm;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.DuplicateTypeException;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.FinalizedEntryReader;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;
import me.mzj.baton.lang.model.InMemoryTypeCatalog;
import me.mzj.baton.lang.model.ModelErrorCode;
import me.mzj.baton.lang.model.ModelFormatException;
import me.mzj.baton.lang.model.PackageKind;
import me.mzj.baton.lang.model.ParamDef;
import me.mzj.baton.lang.model.RefTarget;
import me.mzj.baton.lang.model.TypePackage;
import me.mzj.baton.lang.model.TypePackageReader;
import me.mzj.baton.lang.syntax.ExprNode;
import me.mzj.baton.lang.syntax.ExpressionParser;
import me.mzj.baton.lang.syntax.SyntaxException;
import me.mzj.baton.lang.syntax.ValueNode;
import me.mzj.baton.lang.syntax.ValueParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * 静态检查能力 {@code check.design} 的 JSON 适配及手动试验输入树定位钩子实现（对应 docs/tests/README.md 第三节第 4 小节）。
 */
public final class CheckCapabilities {

    public static final String CHECK_DESIGN = "check.design";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;
    private static final ObjectMapper JSON_TREE_READER = new ObjectMapper();

    public record ExecutedDesignCheck(
            TypePackage designPackage,
            byte[] rawPackageBytes,
            CheckResult result
    ) {
    }

    private CheckCapabilities() {
    }

    public static void registerAll(CapabilityRegistry.Builder builder) {
        builder.register(new RegisteredCapability(
                CapabilityLayer.MODEL_AND_CHECK,
                CHECK_DESIGN,
                "设计包静态检查",
                InputFormat.JSON,
                "见 docs/tests/README.md 三、4 静态检查（返回 {\"errors\": [{\"rule\", \"at\"}, ...]}，或 FORMAT_* 错误码）",
                List.of("TC-S-STRUCT", "TC-S-ARG", "TC-S-EXPR", "TC-X"),
                (in, ctx) -> runCheckDesign(in),
                null,
                null,
                CheckCapabilities::inspectTrialDiagnostics
        ));
    }

    private static JsonNode runCheckDesign(JsonNode input) {
        byte[] rawBytes = extractPackageInputBytes(input);
        List<CatalogEntry.FinalizedEntry> finalizedEntries = readAndValidateFinalized(input);

        TypePackage pkg;
        try {
            pkg = TypePackageReader.read(rawBytes);
        } catch (ModelFormatException ex) {
            return errorEnvelope(ex.code().name());
        }
        if (pkg.packageKind() != PackageKind.DESIGN) {
            return errorEnvelope(ModelErrorCode.FORMAT_VALUE_INVALID.name());
        }

        ExecutedDesignCheck executed = executeOnPackage(pkg, rawBytes, finalizedEntries);
        ArrayNode errorsArr = NF.arrayNode();
        for (CheckError err : executed.result().errors()) {
            ObjectNode item = NF.objectNode();
            item.put("rule", err.rule());
            item.put("at", err.atText());
            errorsArr.add(item);
        }
        ObjectNode ok = NF.objectNode();
        ok.set("errors", errorsArr);
        return okEnvelope(ok);
    }

    private static TrialDiagnostics inspectTrialDiagnostics(JsonNode parsedInput, JsonNode ignoredOkPayload) {
        byte[] rawBytes = extractPackageInputBytes(parsedInput);
        List<CatalogEntry.FinalizedEntry> finalizedEntries = readAndValidateFinalized(parsedInput);
        TypePackage pkg = TypePackageReader.read(rawBytes);
        ExecutedDesignCheck executed = executeOnPackage(pkg, rawBytes, finalizedEntries);

        JsonNode pkgTree;
        try {
            pkgTree = JSON_TREE_READER.readTree(rawBytes);
        } catch (IOException ex) {
            throw new IllegalStateException("解析设计包 JSON 树失败", ex);
        }

        JsonNode inputTree;
        String pathPrefix;
        if (parsedInput.has("package")) {
            inputTree = parsedInput.deepCopy();
            pathPrefix = "package";
        } else if (parsedInput.has("finalized")) {
            ObjectNode wrapper = NF.objectNode();
            wrapper.set("package", pkgTree);
            wrapper.set("finalized", parsedInput.get("finalized").deepCopy());
            inputTree = wrapper;
            pathPrefix = "package";
        } else {
            inputTree = pkgTree;
            pathPrefix = "";
        }

        List<DiagnosticItem> diagnosticItems = new ArrayList<>(executed.result().errors().size());
        for (CheckError err : executed.result().errors()) {
            String srcPath = err.sourcePath();
            String fullPath;
            if (pathPrefix.isEmpty()) {
                fullPath = srcPath;
            } else if (srcPath.isEmpty()) {
                fullPath = pathPrefix;
            } else {
                fullPath = pathPrefix + "." + srcPath;
            }
            diagnosticItems.add(new DiagnosticItem(err.rule(), err.atText(), fullPath));
        }

        return new TrialDiagnostics(inputTree, diagnosticItems);
    }

    public static ExecutedDesignCheck executeOnPackage(
            TypePackage pkg,
            byte[] rawBytes,
            List<CatalogEntry.FinalizedEntry> finalizedEntries
    ) {
        InMemoryTypeCatalog catalog = InMemoryTypeCatalog.withBuiltins();
        for (CatalogEntry.FinalizedEntry fin : finalizedEntries) {
            catalog.addFinalized(fin);
        }
        try {
            catalog.loadPackage(pkg);
        } catch (DuplicateTypeException ex) {
            throw new IllegalStateException("装入设计包草稿失败: " + ex.getMessage(), ex);
        }
        CheckResult result = StaticChecker.checkDesignPackage(pkg, catalog);
        return new ExecutedDesignCheck(pkg, rawBytes, result);
    }

    public static byte[] extractPackageInputBytes(JsonNode input) {
        validateCheckDesignEnvelope(input);
        if (input.has("sample")) {
            return SampleFiles.readSampleBytes(input.get("sample").textValue());
        }
        if (input.has("text")) {
            return input.get("text").textValue().getBytes(StandardCharsets.UTF_8);
        }
        String printed = CanonicalJsonPrinter.printJsonNode(input.get("package"));
        return printed.getBytes(StandardCharsets.UTF_8);
    }

    public static List<CatalogEntry.FinalizedEntry> readAndValidateFinalized(JsonNode input) {
        JsonNode finNode = input.get("finalized");
        if (finNode == null) {
            return List.of();
        }
        if (!finNode.isArray()) {
            throw new CapabilityInputException("check.design 的 finalized 字段必须是 JSON 数组");
        }

        InMemoryTypeCatalog builtinCatalog = InMemoryTypeCatalog.withBuiltins();
        Set<String> priorFinalizedKeys = new HashSet<>();
        List<CatalogEntry.FinalizedEntry> entries = new ArrayList<>(finNode.size());

        for (int idx = 0; idx < finNode.size(); idx++) {
            JsonNode elem = finNode.get(idx);
            if (elem == null || !elem.isObject()) {
                throw new CapabilityInputException("finalized[" + idx + "] 必须是 JSON 对象");
            }
            String elemText = CanonicalJsonPrinter.printJsonNode(elem);
            FinalizedEntrySpec spec;
            try {
                spec = FinalizedEntryReader.readEntry(elemText);
                FinalizedEntryReader.validateStorageConstraints(spec.entry().definition());
            } catch (ModelFormatException ex) {
                throw new CapabilityInputException(
                        "finalized[" + idx + "] 条目格式不合法 (" + ex.code().name() + "): " + ex.getMessage(),
                        ex
                );
            }

            CatalogEntry.FinalizedEntry entry = spec.entry();
            String selfKey = entry.fullName() + "@" + entry.version();
            if (priorFinalizedKeys.contains(selfKey)) {
                throw new CapabilityInputException("finalized 中存在重复的版本条目: " + selfKey);
            }

            if (FinalizedEntryReader.UPGRADE_CASCADE.equals(spec.upgradeReason())) {
                for (StaticTypeRef cause : spec.causes()) {
                    if (!priorFinalizedKeys.contains(cause.format())) {
                        throw new CapabilityInputException(
                                "finalized[" + idx + "] 的 causes 引用了未在前面出现的版本: " + cause.format()
                        );
                    }
                }
            }

            validateFinalizedInternalReferences(entry.definition(), idx, builtinCatalog, priorFinalizedKeys);
            priorFinalizedKeys.add(selfKey);
            entries.add(entry);
        }
        return List.copyOf(entries);
    }

    private static void validateFinalizedInternalReferences(
            CompositeTypeDef def,
            int idx,
            InMemoryTypeCatalog builtinCatalog,
            Set<String> priorFinalizedKeys
    ) {
        Set<String> paramIds = new HashSet<>();
        for (ParamDef p : def.params()) {
            paramIds.add(p.identifier().value());
        }
        Set<String> fieldIds = new HashSet<>();
        for (FieldDef f : def.fields()) {
            fieldIds.add(f.identifier().value());
        }

        for (ParamDef p : def.params()) {
            requireResolvableLockedRef(p.type(), idx, builtinCatalog, priorFinalizedKeys);
        }

        for (FieldDef f : def.fields()) {
            RefTarget rt = f.refTarget();
            if (rt != null) {
                boolean exists = rt.param()
                        ? paramIds.contains(rt.identifier().value())
                        : fieldIds.contains(rt.identifier().value());
                if (!exists) {
                    throw new CapabilityInputException(
                            "finalized[" + idx + "] 字段 " + f.identifier().format()
                                    + " 的 ref_target 在本类型中不存在: " + rt.format()
                    );
                }
            } else {
                requireResolvableLockedRef(f.type(), idx, builtinCatalog, priorFinalizedKeys);
            }

            for (ArgumentDef arg : f.arguments()) {
                try {
                    ValueNode ast = ValueParser.parseArgValue(arg.value());
                    if (ast instanceof ValueNode.TypeValue tv) {
                        requireResolvableLockedRef(tv.type(), idx, builtinCatalog, priorFinalizedKeys);
                    }
                } catch (SyntaxException ignored) {
                }
            }

            for (CheckDef chk : f.fieldChecks()) {
                if (chk.form() == CheckForm.EXPRESSION) {
                    validateLockedTypeLiteralsInExpr(chk.content(), idx, builtinCatalog, priorFinalizedKeys);
                }
            }
        }

        for (CheckDef chk : def.typeChecks()) {
            if (chk.form() == CheckForm.EXPRESSION) {
                validateLockedTypeLiteralsInExpr(chk.content(), idx, builtinCatalog, priorFinalizedKeys);
            }
        }
    }

    private static void validateLockedTypeLiteralsInExpr(
            String exprText,
            int idx,
            InMemoryTypeCatalog builtinCatalog,
            Set<String> priorFinalizedKeys
    ) {
        try {
            ExprNode ast = ExpressionParser.parse(exprText);
            walkExprForLockedTypeLiterals(ast, idx, builtinCatalog, priorFinalizedKeys);
        } catch (SyntaxException ignored) {
        }
    }

    private static void walkExprForLockedTypeLiterals(
            ExprNode node,
            int idx,
            InMemoryTypeCatalog builtinCatalog,
            Set<String> priorFinalizedKeys
    ) {
        switch (node) {
            case ExprNode.OrExpr orExpr -> {
                for (ExprNode sub : orExpr.operands()) {
                    walkExprForLockedTypeLiterals(sub, idx, builtinCatalog, priorFinalizedKeys);
                }
            }
            case ExprNode.AndExpr andExpr -> {
                for (ExprNode sub : andExpr.operands()) {
                    walkExprForLockedTypeLiterals(sub, idx, builtinCatalog, priorFinalizedKeys);
                }
            }
            case ExprNode.NotExpr notExpr ->
                    walkExprForLockedTypeLiterals(notExpr.operand(), idx, builtinCatalog, priorFinalizedKeys);
            case ExprNode.GroupExpr groupExpr ->
                    walkExprForLockedTypeLiterals(groupExpr.inner(), idx, builtinCatalog, priorFinalizedKeys);
            case ExprNode.EmptyCondition ignored -> {
            }
            case ExprNode.BinaryCondition bin -> {
                if (bin.left() instanceof ValueNode.TypeValue tv) {
                    requireResolvableLockedRef(tv.type(), idx, builtinCatalog, priorFinalizedKeys);
                }
                if (bin.right() instanceof ValueNode.TypeValue tv) {
                    requireResolvableLockedRef(tv.type(), idx, builtinCatalog, priorFinalizedKeys);
                }
            }
        }
    }

    private static void requireResolvableLockedRef(
            TypeRef ref,
            int idx,
            InMemoryTypeCatalog builtinCatalog,
            Set<String> priorFinalizedKeys
    ) {
        if (ref instanceof DynamicFieldTypeRef) {
            return;
        }
        if (ref instanceof BuiltinTypeRef b) {
            if (builtinCatalog.findBuiltin(b).isEmpty()) {
                throw new CapabilityInputException(
                        "finalized[" + idx + "] 引用了不存在的内置类型: " + b.format()
                );
            }
            return;
        }
        if (ref instanceof StaticTypeRef s) {
            if (s.version() == null) {
                throw new CapabilityInputException(
                        "finalized[" + idx + "] 中不能包含不带版本号的静态类型引用: " + s.format()
                );
            }
            if (!priorFinalizedKeys.contains(s.format())) {
                throw new CapabilityInputException(
                        "finalized[" + idx + "] 引用了未在前面出现的已定稿版本: " + s.format()
                );
            }
        }
    }

    public static void validateCheckDesignEnvelope(JsonNode input) {
        if (input == null || !input.isObject()) {
            throw new CapabilityInputException("check.design 的输入必须是包含 sample、package 或 text 之一的 JSON 对象");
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
                        throw new CapabilityInputException("check.design 的 sample 字段必须是文件名字符串");
                    }
                }
                case "text" -> {
                    modeCount++;
                    JsonNode t = input.get("text");
                    if (t == null || !t.isTextual()) {
                        throw new CapabilityInputException("check.design 的 text 字段必须是字符串");
                    }
                }
                case "package" -> modeCount++;
                case "finalized" -> {
                    JsonNode fin = input.get("finalized");
                    if (fin == null || !fin.isArray()) {
                        throw new CapabilityInputException("check.design 的 finalized 字段必须是 JSON 数组");
                    }
                }
                default -> throw new CapabilityInputException(
                        "check.design 输入包含未知字段: " + key + "（仅允许 sample、package、text 与可选 finalized）"
                );
            }
        }
        if (modeCount != 1) {
            throw new CapabilityInputException("check.design 的输入必须且只能指定 sample、package 或 text 之一");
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
