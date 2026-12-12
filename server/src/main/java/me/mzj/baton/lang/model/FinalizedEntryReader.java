package me.mzj.baton.lang.model;

import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.model.TypePackageReader.ContainerKind;
import me.mzj.baton.lang.model.TypePackageReader.ObjectSpec;
import me.mzj.baton.lang.model.TypePackageReader.RawArray;
import me.mzj.baton.lang.model.TypePackageReader.RawBoolean;
import me.mzj.baton.lang.model.TypePackageReader.RawJsonValue;
import me.mzj.baton.lang.model.TypePackageReader.RawObject;
import me.mzj.baton.lang.model.TypePackageReader.RawString;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 已定稿版本条目读入器（对应 docs/tests/README.md 第三节第 4、5 小节）：
 * 复用 {@link TypePackageReader} 的四步对象与成员读取规则，另加 {@code version}、{@code upgrade_reason}、
 * {@code causes}、{@code deprecated}（若写出只能为 {@code true}）及单条目存储唯一键/列表规格约束校验。
 */
public final class FinalizedEntryReader {

    public static final String UPGRADE_SELF = "自身修改";
    public static final String UPGRADE_CASCADE = "级联";

    private static final ObjectSpec FINALIZED_OPTIONAL_REASON_SPEC = new ObjectSpec(
            List.of("identifier", "version", "name", "sentence", "fields"),
            Set.of("description", "params", "type_checks", "deprecated", "upgrade_reason"),
            Set.of("causes"),
            Map.of(
                    "params", ContainerKind.ARRAY,
                    "fields", ContainerKind.ARRAY,
                    "type_checks", ContainerKind.ARRAY,
                    "causes", ContainerKind.ARRAY
            )
    );

    private static final ObjectSpec FINALIZED_REQUIRED_REASON_SPEC = new ObjectSpec(
            List.of("identifier", "version", "upgrade_reason", "name", "sentence", "fields"),
            Set.of("description", "params", "type_checks", "deprecated"),
            Set.of("causes"),
            Map.of(
                    "params", ContainerKind.ARRAY,
                    "fields", ContainerKind.ARRAY,
                    "type_checks", ContainerKind.ARRAY,
                    "causes", ContainerKind.ARRAY
            )
    );

    public record FinalizedEntrySpec(
            CatalogEntry.FinalizedEntry entry,
            String upgradeReason,
            List<StaticTypeRef> causes
    ) {
        public FinalizedEntrySpec {
            Objects.requireNonNull(entry, "entry");
            Objects.requireNonNull(upgradeReason, "upgradeReason");
            causes = causes == null ? List.of() : List.copyOf(causes);
        }
    }

    private FinalizedEntryReader() {
    }

    public static FinalizedEntrySpec readEntry(String jsonText) {
        return readEntry(jsonText, false);
    }

    public static FinalizedEntrySpec readEntry(String jsonText, boolean requireUpgradeReason) {
        if (jsonText == null || jsonText.isEmpty() || jsonText.charAt(0) == '\uFEFF') {
            throw TypePackageReader.structureInvalid("已定稿条目原文为空或包含 BOM");
        }
        RawJsonValue root = TypePackageReader.parseStrictJson(jsonText);
        return readFromRaw(root, requireUpgradeReason);
    }

    private static FinalizedEntrySpec readFromRaw(RawJsonValue node, boolean requireUpgradeReason) {
        // 第 1、2 步：外层结构与无条件键
        ObjectSpec spec = requireUpgradeReason ? FINALIZED_REQUIRED_REASON_SPEC : FINALIZED_OPTIONAL_REASON_SPEC;
        RawObject obj = TypePackageReader.validateSteps1And2(node, spec);

        // 第 3 步：决定条件键 upgrade_reason 的取值，再核对 causes 出现条件
        String upgradeReason = UPGRADE_SELF;
        if (obj.has("upgrade_reason")) {
            RawJsonValue reasonNode = obj.get("upgrade_reason");
            if (!(reasonNode instanceof RawString rs)
                    || (!UPGRADE_SELF.equals(rs.value()) && !UPGRADE_CASCADE.equals(rs.value()))) {
                throw TypePackageReader.valueInvalid("非法的 upgrade_reason 取值");
            }
            upgradeReason = rs.value();
        }
        boolean isCascade = UPGRADE_CASCADE.equals(upgradeReason);
        if (isCascade != obj.has("causes")) {
            throw TypePackageReader.structureInvalid("causes 的出现条件与 upgrade_reason 不匹配");
        }

        // 第 4 步上半段：标量属性与 causes、deprecated
        TypeRef idRef = TypePackageReader.requireTypeRef(obj.get("identifier"));
        if (!(idRef instanceof StaticTypeRef targetId) || targetId.version() != null) {
            throw TypePackageReader.valueInvalid("已定稿条目的 identifier 必须是不带版本的静态类型全名");
        }
        int version = TypePackageReader.requirePositiveInt(obj.get("version"));

        List<StaticTypeRef> causes = List.of();
        if (obj.has("causes")) {
            RawArray causesArr = (RawArray) obj.get("causes");
            List<StaticTypeRef> parsedCauses = new ArrayList<>(causesArr.elements().size());
            Set<String> seenCauseTypes = new HashSet<>(causesArr.elements().size());
            for (RawJsonValue cNode : causesArr.elements()) {
                TypeRef cRef = TypePackageReader.requireTypeRef(cNode);
                if (!(cRef instanceof StaticTypeRef cs) || cs.version() == null) {
                    throw TypePackageReader.valueInvalid("causes 元素必须是带版本号的静态类型全名");
                }
                if (!seenCauseTypes.add(cs.name())) {
                    throw TypePackageReader.valueInvalid("causes 中同一类型不能重复出现: " + cs.name());
                }
                if (cs.name().equals(targetId.name()) && cs.version() == version) {
                    throw TypePackageReader.valueInvalid("causes 不能指向本版本自身");
                }
                parsedCauses.add(cs);
            }
            causes = List.copyOf(parsedCauses);
        }

        boolean deprecated = false;
        if (obj.has("deprecated")) {
            RawJsonValue depNode = obj.get("deprecated");
            if (!(depNode instanceof RawBoolean rb) || !rb.value()) {
                throw TypePackageReader.valueInvalid("已定稿条目的 deprecated 若写出只能为 true");
            }
            deprecated = true;
        }

        String name = TypePackageReader.requirePureText(obj.get("name"));
        String description = obj.has("description")
                ? TypePackageReader.requirePureText(obj.get("description"))
                : null;
        String sentence = TypePackageReader.requireSourceText(obj.get("sentence"));

        // 第 4 步下半段：复用 TypePackageReader 读取 params -> fields -> type_checks（非内置条目）
        List<ParamDef> params = List.of();
        if (obj.has("params")) {
            RawArray paramArr = (RawArray) obj.get("params");
            List<ParamDef> list = new ArrayList<>(paramArr.elements().size());
            for (RawJsonValue elem : paramArr.elements()) {
                list.add(TypePackageReader.readParamDef(elem));
            }
            params = List.copyOf(list);
        }

        RawArray fieldArr = (RawArray) obj.get("fields");
        List<FieldDef> fields = new ArrayList<>(fieldArr.elements().size());
        for (RawJsonValue elem : fieldArr.elements()) {
            fields.add(TypePackageReader.readFieldDef(elem, false));
        }

        List<CheckDef> typeChecks = List.of();
        if (obj.has("type_checks")) {
            RawArray checkArr = (RawArray) obj.get("type_checks");
            List<CheckDef> list = new ArrayList<>(checkArr.elements().size());
            for (RawJsonValue elem : checkArr.elements()) {
                list.add(TypePackageReader.readCheckDef(elem, false, true, null));
            }
            typeChecks = List.copyOf(list);
        }

        CompositeTypeDef def = new CompositeTypeDef(
                targetId,
                name,
                description,
                params,
                sentence,
                fields,
                typeChecks
        );
        CatalogEntry.FinalizedEntry finalizedEntry = new CatalogEntry.FinalizedEntry(version, deprecated, def);
        return new FinalizedEntrySpec(finalizedEntry, upgradeReason, causes);
    }

    public static void validateStorageConstraints(CompositeTypeDef def) {
        Set<String> seenParamIds = new HashSet<>();
        Set<String> seenParamNames = new HashSet<>();
        for (ParamDef p : def.params()) {
            if (!seenParamIds.add(p.identifier().value()) || !seenParamNames.add(p.name())) {
                throw TypePackageReader.valueInvalid("已定稿条目内参数标识符或名称重复");
            }
        }
        Set<String> seenFieldIds = new HashSet<>();
        Set<String> seenFieldNames = new HashSet<>();
        for (FieldDef f : def.fields()) {
            if (!seenFieldIds.add(f.identifier().value()) || !seenFieldNames.add(f.name())) {
                throw TypePackageReader.valueInvalid("已定稿条目内字段标识符或名称重复");
            }
            ListSpec ls = f.listSpec();
            if (ls != null && ls.maxItems() != null
                    && (ls.maxItems() < ls.minItems() || ls.maxItems() < 1)) {
                throw TypePackageReader.valueInvalid("已定稿条目内列表规格不合法");
            }
            Set<String> seenArgParams = new HashSet<>();
            for (ArgumentDef a : f.arguments()) {
                if (!seenArgParams.add(a.param().value())) {
                    throw TypePackageReader.valueInvalid("已定稿条目内同一字段重复传参");
                }
            }
        }
    }
}
