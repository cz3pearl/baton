package me.mzj.baton.lang.check;

import me.mzj.baton.lang.lex.DefMember;
import me.mzj.baton.lang.lex.DefTargetType;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.ParamDef;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 单个复合类型的成员表与 S20（标识符与名称唯一性）构建器：
 * 按对象身份保留同类首个存活参数和首个存活字段，记录因违反 S19/V3 而进入“类型无法确定”的成员。
 */
final class MemberIndex {

    record IndexedParam(ParamDef param, int rawIndex) {
    }

    record IndexedField(FieldDef field, int rawIndex) {
    }

    private final List<IndexedParam> firstParams;
    private final Map<String, IndexedParam> firstParamById;
    private final List<IndexedField> firstFields;
    private final Map<String, IndexedField> firstFieldById;
    private final IdentityHashMap<FieldDef, IndexedField> liveFieldByIdentity;
    private final IdentityHashMap<FieldDef, Boolean> badTypeFields = new IdentityHashMap<>();
    private final IdentityHashMap<ParamDef, Boolean> badTypeParams = new IdentityHashMap<>();

    private MemberIndex(
            List<IndexedParam> firstParams,
            Map<String, IndexedParam> firstParamById,
            List<IndexedField> firstFields,
            Map<String, IndexedField> firstFieldById,
            IdentityHashMap<FieldDef, IndexedField> liveFieldByIdentity
    ) {
        this.firstParams = Collections.unmodifiableList(firstParams);
        this.firstParamById = Collections.unmodifiableMap(firstParamById);
        this.firstFields = Collections.unmodifiableList(firstFields);
        this.firstFieldById = Collections.unmodifiableMap(firstFieldById);
        this.liveFieldByIdentity = liveFieldByIdentity;
    }

    /**
     * 为需要执行 S20 检查的目标类型构建成员表并收集 S20 报错。
     */
    static MemberIndex buildAndCheckS20(
            CheckContext ctx,
            CompositeTypeDef typeDef,
            DefTargetType targetType,
            String typePathPrefix
    ) {
        return buildInternal(ctx, typeDef, targetType, typePathPrefix, true);
    }

    /**
     * 为仅用于路径下钻或跨类型读取的其他复合类型构建只读成员表（不产报错）。
     */
    static MemberIndex buildReadOnly(CompositeTypeDef typeDef) {
        return buildInternal(null, typeDef, null, "", false);
    }

    private static MemberIndex buildInternal(
            CheckContext ctx,
            CompositeTypeDef typeDef,
            DefTargetType targetType,
            String typePathPrefix,
            boolean reportS20
    ) {
        List<IndexedParam> firstParams = new ArrayList<>();
        Map<String, IndexedParam> firstParamById = new LinkedHashMap<>();
        List<IndexedField> firstFields = new ArrayList<>();
        Map<String, IndexedField> firstFieldById = new LinkedHashMap<>();
        IdentityHashMap<FieldDef, IndexedField> liveFieldByIdentity = new IdentityHashMap<>();

        // S20：标识符按“参数在前、字段在后”判重；参数名称对全部参数判重；字段名称对全部字段判重
        Set<String> seenAllIds = new HashSet<>();
        Set<String> seenParamIds = new HashSet<>();
        List<ParamDef> params = typeDef.params();
        for (int pi = 0; pi < params.size(); pi++) {
            ParamDef p = params.get(pi);
            String pid = p.identifier().value();
            if (!seenAllIds.add(pid) && reportS20) {
                ctx.report(
                        "S20",
                        targetType,
                        new DefMember.Param(pid),
                        CheckContext.joinPath(typePathPrefix, "params." + pi)
                );
            }
            if (seenParamIds.add(pid)) {
                IndexedParam ip = new IndexedParam(p, pi);
                firstParams.add(ip);
                firstParamById.put(pid, ip);
            }
        }

        if (reportS20) {
            Set<String> seenParamNames = new HashSet<>();
            for (int pi = 0; pi < params.size(); pi++) {
                ParamDef p = params.get(pi);
                if (!seenParamNames.add(p.name())) {
                    ctx.report(
                            "S20",
                            targetType,
                            new DefMember.Param(p.identifier().value()),
                            CheckContext.joinPath(typePathPrefix, "params." + pi)
                    );
                }
            }
        }

        Set<String> seenFieldIds = new HashSet<>();
        Set<String> seenFieldNames = new HashSet<>();
        List<FieldDef> fields = typeDef.fields();
        for (int fi = 0; fi < fields.size(); fi++) {
            FieldDef f = fields.get(fi);
            String fid = f.identifier().value();
            String fieldPath = CheckContext.joinPath(typePathPrefix, "fields." + fi);
            if (!seenAllIds.add(fid) && reportS20) {
                ctx.report("S20", targetType, new DefMember.Field(fid), fieldPath);
            }
            if (!seenFieldNames.add(f.name()) && reportS20) {
                ctx.report("S20", targetType, new DefMember.Field(fid), fieldPath);
            }
            // 同类字段重名时只保留第一个；与参数同标识符的首个字段照常受检（{x} 与 {$x} 写法不同）
            if (seenFieldIds.add(fid)) {
                IndexedField ifld = new IndexedField(f, fi);
                firstFields.add(ifld);
                firstFieldById.put(fid, ifld);
                liveFieldByIdentity.put(f, ifld);
            }
        }

        return new MemberIndex(firstParams, firstParamById, firstFields, firstFieldById, liveFieldByIdentity);
    }

    List<IndexedParam> firstParams() {
        return firstParams;
    }

    IndexedParam findParam(String identifier) {
        return firstParamById.get(identifier);
    }

    List<IndexedField> firstFields() {
        return firstFields;
    }

    IndexedField findField(String identifier) {
        return firstFieldById.get(identifier);
    }

    boolean isLiveField(FieldDef field) {
        return liveFieldByIdentity.containsKey(field);
    }

    IndexedField indexedOfLiveField(FieldDef field) {
        return liveFieldByIdentity.get(field);
    }

    void markBadTypeField(FieldDef field) {
        badTypeFields.put(field, Boolean.TRUE);
    }

    boolean isBadTypeField(FieldDef field) {
        return badTypeFields.containsKey(field);
    }

    void markBadTypeParam(ParamDef param) {
        badTypeParams.put(param, Boolean.TRUE);
    }

    boolean isBadTypeParam(ParamDef param) {
        return badTypeParams.containsKey(param);
    }
}
