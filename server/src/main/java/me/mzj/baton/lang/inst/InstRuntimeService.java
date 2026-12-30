package me.mzj.baton.lang.inst;

import me.mzj.baton.lang.check.StaticChecker;
import me.mzj.baton.lang.db.DbConstraintClassifier;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.inst.PutFieldInput.ExtractionInput;
import me.mzj.baton.lang.inst.PutFieldInput.SourceInput;
import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.DefPosition;
import me.mzj.baton.lang.lex.DynamicFieldTypeRef;
import me.mzj.baton.lang.lex.InstancePosition;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.LiteralKind;
import me.mzj.baton.lang.lex.Literals;
import me.mzj.baton.lang.lex.MaterialPosition;
import me.mzj.baton.lang.lex.PathSegment;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.link.IdentUsage;
import me.mzj.baton.lang.link.LinkErrorCode;
import me.mzj.baton.lang.link.LinkException;
import me.mzj.baton.lang.link.RunIdentAllocator;
import me.mzj.baton.lang.model.CatalogEntry;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.FieldDef;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;
import me.mzj.baton.lang.model.ParamDef;
import me.mzj.baton.lang.model.Quantity;
import me.mzj.baton.lang.model.RefTarget;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 步骤 4.2 运行期实例、实例素材、字段状态与提取结果核心服务（纯 JDBC，零 Spring / 厂商驱动 / Web 层依赖）：
 * <ul>
 *   <li>外键链实时机械推导规范实例位置（原则 R3，不落盘冗余位置字符串）；</li>
 *   <li>根实例首次复用执行标识，作废重建、下层子实例与值/引用列表项统一分配不复用全局标识（R1、E1、G3）；</li>
 *   <li>已完成或已作废实例拒绝任何素材追加、子实例创建、字段改写与重复完成（G4）；</li>
 *   <li>全部写操作均先在写事务外经只读连接预查不可变目标主键与所属 {@code execution_id}，进入写事务后首条 SQL 直接按主键
 *       {@code WHERE id = ? FOR UPDATE} 排他锁定所属 {@code run_execution}（推迟 MVCC {@code ReadView} 建立至持锁之后），
 *       并在事务内按主键 {@code WHERE id = ? FOR UPDATE} 锁定可变运行态行（仅获取 {@code LOCK_REC_NOT_GAP} 记录锁，消除跨执行二级索引上确界间隙锁死锁与陈旧快照撕裂）。</li>
 * </ul>
 */
public final class InstRuntimeService {

    public static final int MAX_IDENT_LENGTH = 32;
    public static final int MAX_FIELD_IDENT_LENGTH = 64;
    public static final int MAX_VOID_REASON_LENGTH = 255;
    public static final int MAX_MISSING_META_LENGTH = 255;
    public static final int MAX_LITERAL_VALUE_LENGTH = 4000;

    public static final Set<String> DEF_TYPES = Set.of(
            "def/core/value_type_def",
            "def/core/composite_type_def"
    );

    public static final Set<String> R6_BUILTIN_COMPOSITES = Set.of(
            "def/core/value_type_def",
            "def/core/composite_type_def",
            "def/core/field",
            "def/core/list_spec",
            "def/core/param",
            "def/core/argument",
            "def/core/check"
    );

    public static final Set<String> SIX_VALUE_BUILTINS = Set.of(
            "def/core/text",
            "def/core/number",
            "def/core/boolean",
            "def/core/time_point",
            "def/core/time_span",
            "def/core/relative_time"
    );

    public static final Set<String> BUILTIN_LITERAL_TYPES = Set.of(
            "def/core/text",
            "def/core/number",
            "def/core/boolean",
            "def/core/time_point",
            "def/core/time_span",
            "def/core/relative_time",
            "def/core/type_ref"
    );

    private static final int IN_CLAUSE_CHUNK_SIZE = 400;

    private final DataSource dataSource;

    public InstRuntimeService(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
    }

    // =========================================================================
    // 1. inst.create_root
    // =========================================================================

    public InstanceSnapshot createRoot(String executionId, List<String> materials) {
        List<MaterialPosition> parsedMaterials = validateCreateRootLayer2(executionId, materials);

        if (executionId.length() > MAX_IDENT_LENGTH) {
            throw new InstException(InstErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }

        Long precheckedExecRowId = precheckExecutionRowIdReadOnly(executionId);
        if (precheckedExecRowId == null) {
            throw new InstException(InstErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }

        return JdbcTransactions.write(dataSource, conn -> {
            // 写事务首条 SQL 直接按主键排他锁定所属 run_execution（仅 LOCK_REC_NOT_GAP 行锁，零间隙锁）
            ExecutionHeader exec = lockExecutionByIdOrNull(conn, precheckedExecRowId);
            if (exec == null) {
                throw new InstException(InstErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
            }
            return executeCreateRootLocked(conn, exec, parsedMaterials);
        });
    }

    /**
     * 在已按主键排他锁定所属 {@code run_execution} 的同一写事务连接上创建根复合实例（同事务内新登记的素材文档立即可见）。
     */
    public InstanceSnapshot createRootOnConnection(
            Connection conn,
            long lockedExecutionRowId,
            String executionId,
            List<String> materials
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        List<MaterialPosition> parsedMaterials = validateCreateRootLayer2(executionId, materials);

        if (executionId.length() > MAX_IDENT_LENGTH) {
            throw new InstException(InstErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }
        ExecutionHeader exec = findExecutionById(conn, lockedExecutionRowId);
        if (exec == null || !exec.ident().equals(executionId)) {
            throw new InstException(InstErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }
        return executeCreateRootLocked(conn, exec, parsedMaterials);
    }

    private static List<MaterialPosition> validateCreateRootLayer2(String executionId, List<String> materials) {
        // 第 2 层：① execution_id -> ② materials
        requireExecutionIdLexical(executionId);
        if (materials == null) {
            throw new InstException(InstErrorCode.FORMAT_VALUE_INVALID, "materials 必须是数组");
        }
        if (materials.isEmpty()) {
            throw new InstException(InstErrorCode.FORMAT_STRUCTURE_INVALID, "materials 不能为空数组");
        }
        return parseMaterialPositions(materials);
    }

    private static InstanceSnapshot executeCreateRootLocked(
            Connection conn,
            ExecutionHeader exec,
            List<MaterialPosition> parsedMaterials
    ) throws SQLException {
        if (existsActiveRoot(conn, exec.rowId())) {
            throw new InstException(
                    InstErrorCode.ROOT_INSTANCE_ALREADY_EXISTS,
                    "当前执行已存在未作废的根实例: " + exec.ident()
            );
        }

        Map<Integer, MaterialDocMeta> docMap = loadMaterialDocsOfExecution(conn, exec.rowId());
        List<ResolvedMaterialSlice> resolvedMaterials = resolveMaterialsInExecution(parsedMaterials, docMap);

        boolean hasPriorRoot = existsAnyRoot(conn, exec.rowId());
        boolean execIdentOccupied = existsInstanceIdent(conn, exec.ident());
        String rootIdent;
        if (!hasPriorRoot && !execIdentOccupied) {
            rootIdent = exec.ident();
        } else {
            rootIdent = allocateOneInstanceIdent(conn);
        }

        JdbcTypeCatalog catalog = JdbcTypeCatalog.onConnection(conn).withoutDrafts();
        CompositeTypeInfo entryTypeInfo = loadCompositeTypeInfo(conn, catalog, exec.entryVersionId());

        long rootRowId = insertCompositeInstanceRow(
                conn,
                rootIdent,
                exec.rowId(),
                null,
                null,
                null,
                exec.entryVersionId()
        );
        insertInstanceMaterials(conn, rootRowId, resolvedMaterials, InstanceMaterialSource.INHERITED);
        insertInitialFieldStates(conn, rootRowId, entryTypeInfo.typeDef());

        ExecutionRuntimeContext ctx = loadExecutionRuntimeContext(conn, catalog, exec);
        return buildCompositeSnapshot(ctx, ctx.instancesById.get(rootRowId));
    }

    // =========================================================================
    // 2. inst.create_child
    // =========================================================================

    public InstanceSnapshot createChild(
            String parentInstanceId,
            String field,
            Integer itemSeq,
            String type,
            List<String> materials
    ) {
        ValidatedCreateChildInput parsed = validateCreateChildLayer2(
                parentInstanceId, field, itemSeq, type, materials
        );

        TargetImmutableHeader header = precheckCompositeTargetReadOnly(parentInstanceId);

        return JdbcTransactions.write(dataSource, conn -> {
            // 写事务首条 SQL 直接排他锁定所属 run_execution
            ExecutionHeader exec = lockExecutionById(conn, header.executionRowId());
            return executeCreateChildLocked(
                    conn, exec, header.instanceRowId(), parentInstanceId, field, itemSeq, type, parsed
            );
        });
    }

    /**
     * 在已按主键排他锁定所属 {@code run_execution} 的同一写事务连接上创建下层复合实例或定义数据实例
     *（直接在当前连接上定位父实例，可见同事务刚新建尚未提交的祖先实例）。
     */
    public InstanceSnapshot createChildOnConnection(
            Connection conn,
            long lockedExecutionRowId,
            String parentInstanceId,
            String field,
            Integer itemSeq,
            String type,
            List<String> materials
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        ValidatedCreateChildInput parsed = validateCreateChildLayer2(
                parentInstanceId, field, itemSeq, type, materials
        );
        ResolvedCompositeOnConnection resolved = resolveCompositeTargetOnConnection(
                conn, lockedExecutionRowId, parentInstanceId
        );
        return executeCreateChildLocked(
                conn, resolved.exec(), resolved.instanceRowId(), parentInstanceId, field, itemSeq, type, parsed
        );
    }

    private record ValidatedCreateChildInput(
            TypeRef parsedType,
            List<MaterialPosition> parsedMaterials
    ) {
    }

    private static ValidatedCreateChildInput validateCreateChildLayer2(
            String parentInstanceId,
            String field,
            Integer itemSeq,
            String type,
            List<String> materials
    ) {
        // 第 2 层：① parent_instance_id -> ② field -> ③ item_seq -> ④ type -> ⑤ materials
        requireInstanceIdLexical(parentInstanceId);
        requireIdentifierLexical(field);
        if (itemSeq != null && itemSeq < 1) {
            throw new InstException(InstErrorCode.FORMAT_VALUE_INVALID, "item_seq 必须为正整数: " + itemSeq);
        }
        TypeRef parsedType = parseStaticOrBuiltinTypeForCreateChild(type);
        List<MaterialPosition> parsedMaterials = materials == null || materials.isEmpty()
                ? List.of()
                : parseMaterialPositions(materials);
        return new ValidatedCreateChildInput(parsedType, parsedMaterials);
    }

    private static InstanceSnapshot executeCreateChildLocked(
            Connection conn,
            ExecutionHeader exec,
            long parentInstanceRowId,
            String parentInstanceId,
            String field,
            Integer itemSeq,
            String type,
            ValidatedCreateChildInput parsed
    ) throws SQLException {
        JdbcTypeCatalog catalog = JdbcTypeCatalog.onConnection(conn).withoutDrafts();

        InstanceRow parent = loadSingleInstanceForUpdate(conn, parentInstanceRowId);
        if (parent == null || parent.nodeKind != InstanceNodeKind.COMPOSITE) {
            throw new InstException(InstErrorCode.INSTANCE_NOT_FOUND, "未找到父复合实例: " + parentInstanceId);
        }
        if (parent.status == InstanceStatus.COMPLETED || parent.voided) {
            throw new InstException(InstErrorCode.INSTANCE_IMMUTABLE, "已完成或已作废的实例不能新增下层实例: " + parentInstanceId);
        }

        CompositeTypeInfo parentTypeInfo = loadCompositeTypeInfo(conn, catalog, parent.typeVersionId);
        FieldDef fDef = findDeclaredField(parentTypeInfo.typeDef(), field);
        if (fDef == null) {
            throw new InstException(
                    InstErrorCode.FIELD_NOT_DECLARED,
                    "字段未在父实例类型中声明: " + parentTypeInfo.typeName() + "#" + field
            );
        }

        // ④ VERSION_NOT_FOUND 严格优先于 FIELD_KIND_MISMATCH
        TargetVersionLookup targetVer = findTypeVersionInCatalog(conn, parsed.parsedType());
        if (targetVer == null) {
            throw new InstException(InstErrorCode.VERSION_NOT_FOUND, "类型版本在类型库中不存在: " + type);
        }

        // ⑤ FIELD_KIND_MISMATCH
        if (!"COMPOSITE".equals(targetVer.category())) {
            throw new InstException(InstErrorCode.FIELD_KIND_MISMATCH, "目标类型不是复合类型: " + type);
        }
        if (fDef.refTarget() != null || !fDef.type().format().equals(type)) {
            throw new InstException(
                    InstErrorCode.FIELD_KIND_MISMATCH,
                    "子实例类型与父字段声明不匹配: " + type
            );
        }
        if (fDef.quantity() == Quantity.LIST) {
            if (itemSeq == null) {
                throw new InstException(InstErrorCode.FIELD_KIND_MISMATCH, "列表复合字段创建子实例必须提供 item_seq");
            }
        } else if (itemSeq != null) {
            throw new InstException(InstErrorCode.FIELD_KIND_MISMATCH, "非列表复合字段创建子实例不能提供 item_seq");
        }

        // ⑥ 素材存在性与边界
        List<ResolvedMaterialSlice> resolvedMaterials = List.of();
        if (!parsed.parsedMaterials().isEmpty()) {
            Map<Integer, MaterialDocMeta> docMap = loadMaterialDocsOfExecution(conn, exec.rowId());
            resolvedMaterials = resolveMaterialsInExecution(parsed.parsedMaterials(), docMap);
        }

        // ⑦ 活跃槽位冲突与列宽检查（零标识消耗）
        if (existsActiveChildSlot(conn, parent.rowId, field, itemSeq)) {
            throw new InstException(
                    InstErrorCode.STORAGE_CONFLICT,
                    "父实例同一字段/列表槽位已存在未作废子实例: " + parentInstanceId + "#" + field
            );
        }
        if (field.length() > MAX_FIELD_IDENT_LENGTH) {
            throw new InstException(InstErrorCode.STORAGE_CONFLICT, "父字段标识符超过列宽上限: " + field);
        }

        String childIdent = allocateOneInstanceIdent(conn);
        CompositeTypeInfo childTypeInfo = loadCompositeTypeInfo(conn, catalog, targetVer.versionRowId());

        long childRowId = insertCompositeInstanceRow(
                conn,
                childIdent,
                exec.rowId(),
                parent.rowId,
                field,
                itemSeq,
                targetVer.versionRowId()
        );
        if (!resolvedMaterials.isEmpty()) {
            insertInstanceMaterials(conn, childRowId, resolvedMaterials, InstanceMaterialSource.INHERITED);
        }
        insertInitialFieldStates(conn, childRowId, childTypeInfo.typeDef());

        ExecutionRuntimeContext ctx = loadExecutionRuntimeContext(conn, catalog, exec);
        return buildCompositeSnapshot(ctx, ctx.instancesById.get(childRowId));
    }

    // =========================================================================
    // 3. inst.append_material
    // =========================================================================

    public InstanceSnapshot appendMaterial(String instanceId, String position, String sourceLabel) {
        ValidatedAppendMaterialInput parsed = validateAppendMaterialLayer2(instanceId, position, sourceLabel);

        TargetImmutableHeader header = precheckCompositeTargetReadOnly(instanceId);

        return JdbcTransactions.write(dataSource, conn -> {
            // 写事务首条 SQL 直接排他锁定所属 run_execution
            ExecutionHeader exec = lockExecutionById(conn, header.executionRowId());
            return executeAppendMaterialLocked(conn, exec, header.instanceRowId(), instanceId, parsed);
        });
    }

    /**
     * 在已按主键排他锁定所属 {@code run_execution} 的同一写事务连接上为目标复合实例追加一段素材
     *（与 {@link #appendMaterial(String, String, String)} 共用锁序与校验逻辑，可见同事务刚新建尚未提交的实例）。
     */
    public InstanceSnapshot appendMaterialOnConnection(
            Connection conn,
            long lockedExecutionRowId,
            String instanceId,
            String position,
            String sourceLabel
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        ValidatedAppendMaterialInput parsed = validateAppendMaterialLayer2(instanceId, position, sourceLabel);
        ResolvedCompositeOnConnection resolved = resolveCompositeTargetOnConnection(
                conn, lockedExecutionRowId, instanceId
        );
        return executeAppendMaterialLocked(
                conn, resolved.exec(), resolved.instanceRowId(), instanceId, parsed
        );
    }

    private record ValidatedAppendMaterialInput(
            MaterialPosition parsedPosition,
            InstanceMaterialSource source
    ) {
    }

    private static ValidatedAppendMaterialInput validateAppendMaterialLayer2(
            String instanceId,
            String position,
            String sourceLabel
    ) {
        // 第 2 层：① instance_id -> ② position -> ③ source
        requireInstanceIdLexical(instanceId);
        MaterialPosition mp = parseSingleMaterialPosition(position);
        InstanceMaterialSource source = InstanceMaterialSource.tryFromLabel(sourceLabel)
                .filter(InstanceMaterialSource::isAppendAllowed)
                .orElseThrow(() -> new InstException(
                        InstErrorCode.FORMAT_VALUE_INVALID,
                        "追加实例素材的来源仅允许 '回查并入' 或 '用户补充': " + sourceLabel
                ));
        return new ValidatedAppendMaterialInput(mp, source);
    }

    private static InstanceSnapshot executeAppendMaterialLocked(
            Connection conn,
            ExecutionHeader exec,
            long targetInstanceRowId,
            String instanceId,
            ValidatedAppendMaterialInput parsed
    ) throws SQLException {
        JdbcTypeCatalog catalog = JdbcTypeCatalog.onConnection(conn).withoutDrafts();

        InstanceRow inst = loadSingleInstanceForUpdate(conn, targetInstanceRowId);
        if (inst == null || inst.nodeKind != InstanceNodeKind.COMPOSITE) {
            throw new InstException(InstErrorCode.INSTANCE_NOT_FOUND, "未找到目标复合实例: " + instanceId);
        }
        if (inst.status == InstanceStatus.COMPLETED || inst.voided) {
            throw new InstException(InstErrorCode.INSTANCE_IMMUTABLE, "已完成或已作废的实例不能追加素材: " + instanceId);
        }

        Map<Integer, MaterialDocMeta> docMap = loadMaterialDocsOfExecution(conn, exec.rowId());
        ResolvedMaterialSlice slice = resolveSingleMaterialInExecution(parsed.parsedPosition(), docMap);

        int nextSeq = queryMaxInstanceMaterialSeqLockingByPk(conn, inst.rowId) + 1;
        insertSingleInstanceMaterial(conn, inst.rowId, nextSeq, slice, parsed.source());

        ExecutionRuntimeContext ctx = loadExecutionRuntimeContext(conn, catalog, exec);
        return buildCompositeSnapshot(ctx, ctx.instancesById.get(inst.rowId));
    }

    // =========================================================================
    // 4. inst.put_field
    // =========================================================================

    public InstanceSnapshot putField(PutFieldInput input) {
        Objects.requireNonNull(input, "input");
        // 第 2 层校验
        validatePutFieldLayer2(input);

        TargetImmutableHeader header = precheckCompositeTargetReadOnly(input.instanceId());

        return JdbcTransactions.write(dataSource, conn -> {
            // 写事务首条 SQL 直接按主键排他锁定所属 run_execution（避免二级索引范围 FOR UPDATE 引发跨执行上确界间隙锁死锁）
            ExecutionHeader exec = lockExecutionById(conn, header.executionRowId());
            return executePutFieldLocked(conn, exec, header.instanceRowId(), input);
        });
    }

    /**
     * 在已按主键排他锁定所属 {@code run_execution} 的同一写事务连接上写入字段状态与提取结果
     *（直接在当前连接上定位宿主复合实例，可见同事务刚新建尚未提交的实例与子实例）。
     */
    public InstanceSnapshot putFieldOnConnection(
            Connection conn,
            long lockedExecutionRowId,
            PutFieldInput input
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(input, "input");
        validatePutFieldLayer2(input);
        ResolvedCompositeOnConnection resolved = resolveCompositeTargetOnConnection(
                conn, lockedExecutionRowId, input.instanceId()
        );
        return executePutFieldLocked(conn, resolved.exec(), resolved.instanceRowId(), input);
    }

    private static InstanceSnapshot executePutFieldLocked(
            Connection conn,
            ExecutionHeader exec,
            long targetInstanceRowId,
            PutFieldInput input
    ) throws SQLException {
        loadSingleInstanceForUpdate(conn, targetInstanceRowId);
        JdbcTypeCatalog catalog = JdbcTypeCatalog.onConnection(conn).withoutDrafts();
        ExecutionRuntimeContext ctx = loadExecutionRuntimeContext(conn, catalog, exec);

        InstanceRow inst = ctx.instancesById.get(targetInstanceRowId);
        if (inst == null || inst.nodeKind != InstanceNodeKind.COMPOSITE) {
            throw new InstException(InstErrorCode.INSTANCE_NOT_FOUND, "未找到目标复合实例: " + input.instanceId());
        }
        if (inst.status == InstanceStatus.COMPLETED || inst.voided) {
            throw new InstException(
                    InstErrorCode.INSTANCE_IMMUTABLE,
                    "已完成或已作废的实例不能修改字段状态或值: " + input.instanceId()
            );
        }

        CompositeTypeInfo hostTypeInfo = ctx.typeInfoByVersionId.get(inst.typeVersionId);
        String fld = input.field();
        int fIdx = findDeclaredFieldIndex(hostTypeInfo.typeDef(), fld);
        if (fIdx < 0) {
            throw new InstException(
                    InstErrorCode.FIELD_NOT_DECLARED,
                    "字段未在实例类型中声明: " + hostTypeInfo.typeName() + "#" + fld
            );
        }
        FieldDef fDef = hostTypeInfo.typeDef().fields().get(fIdx);
        Quantity fq = fDef.quantity();
        FieldStateRow curField = inst.fieldsByIdent.get(fld);
        if (curField == null) {
            throw new IllegalStateException("实例缺少已初始化的 run_field_state 行: " + inst.ident + "#" + fld);
        }
        lockRowByPkForUpdate(conn, "run_field_state", curField.rowId);
        for (FieldValueRow fv : curField.values) {
            lockRowByPkForUpdate(conn, "run_field_value", fv.rowId);
        }

        // 第 3 层 ④：已落地 run_instance 节点禁重写、数量与 result/items 形态、必填空已确认、{base} 反向相容、出处与值校验
        boolean isList = fq == Quantity.LIST;
        if (isList) {
            if (!curField.values.isEmpty()) {
                throw new InstException(
                        InstErrorCode.FIELD_VALUE_INVALID,
                        "已落地列表项的列表字段禁止通过 put_field 重写或清空: " + inst.ident + "#" + fld
                );
            }
            if (input.hasResult()) {
                throw new InstException(InstErrorCode.FIELD_VALUE_INVALID, "列表字段不能传入单值 result");
            }
        } else {
            if (!curField.values.isEmpty()) {
                ValueKind prevKind = curField.values.get(0).valueKind;
                if (prevKind == ValueKind.COMPOSITE || prevKind == ValueKind.DEF_DATA) {
                    throw new InstException(
                            InstErrorCode.FIELD_VALUE_INVALID,
                            "已绑定下层实例或定义数据实例的字段禁止通过 put_field 重写: " + inst.ident + "#" + fld
                    );
                }
            }
            if (input.hasItems()) {
                throw new InstException(InstErrorCode.FIELD_VALUE_INVALID, "非列表字段不能传入 items");
            }
            if (fq == Quantity.REQUIRED && !input.hasResult() && input.status() == FieldStatus.CONFIRMED) {
                throw new InstException(
                        InstErrorCode.FIELD_VALUE_INVALID,
                        "必填字段未提供提取结果时不能置为 '已确认': " + inst.ident + "#" + fld
                );
            }
        }

        // value_type_def 重写或清空 base 时反向校验已存的 options / min_value / max_value 字面量
        if ("def/core/value_type_def".equals(hostTypeInfo.typeName()) && "base".equals(fld)) {
            List<String> existingBaseLiterals = collectExistingValueTypeDefBaseDependentLiterals(inst);
            if (!existingBaseLiterals.isEmpty()) {
                if (!input.hasResult() || input.result().valueKind() != ValueKind.LITERAL) {
                    throw new InstException(
                            InstErrorCode.FIELD_VALUE_INVALID,
                            "value_type_def 已存有 {base} 子字段字面量时不能清空 base"
                    );
                }
                String newBase = input.result().value();
                if (!SIX_VALUE_BUILTINS.contains(newBase)) {
                    throw new InstException(
                            InstErrorCode.FIELD_VALUE_INVALID,
                            "value_type_def 的 base 必须为 6 种内置值类型之一: " + newBase
                    );
                }
                for (String lit : existingBaseLiterals) {
                    if (!isBuiltinLiteralValueValid(newBase, lit, false)) {
                        throw new InstException(
                                InstErrorCode.FIELD_VALUE_INVALID,
                                "新 base (" + newBase + ") 与已存 {base} 子字段字面量不相容: " + lit
                        );
                    }
                }
            }
        }

        List<ExtractionInput> erInputs;
        if (input.hasResult()) {
            erInputs = List.of(input.result());
        } else if (isList && input.hasItems() && input.items() != null) {
            erInputs = input.items();
        } else {
            erInputs = List.of();
        }

        List<Long> resolvedChildRowIds = new ArrayList<>(erInputs.size());
        for (int i = 0; i < erInputs.size(); i++) {
            int seqI = i + 1;
            ExtractionInput er = erInputs.get(i);
            ValueKind vk = er.valueKind();
            ValueSourceKind skind = er.source().kind();

            // 宿主类型与出处种类配对
            if (R6_BUILTIN_COMPOSITES.contains(hostTypeInfo.typeName())) {
                if (skind != ValueSourceKind.DEFINITION) {
                    throw new InstException(
                            InstErrorCode.FIELD_VALUE_INVALID,
                            "R6 内置定义及部件实例字段出处必须为 '定义'"
                    );
                }
            } else {
                boolean isDefField = fDef.type() != null && DEF_TYPES.contains(fDef.type().format());
                if (isDefField && skind != ValueSourceKind.DEFINITION) {
                    throw new InstException(InstErrorCode.FIELD_VALUE_INVALID, "定义字段的出处必须为 '定义'");
                }
                if (!isDefField && skind == ValueSourceKind.DEFINITION) {
                    throw new InstException(InstErrorCode.FIELD_VALUE_INVALID, "普通静态业务字段的出处不能为 '定义'");
                }
            }

            Long childRowIdForItem = null;
            if (fDef.refTarget() != null) {
                if (vk != ValueKind.REF) {
                    throw new InstException(InstErrorCode.FIELD_VALUE_INVALID, "引用字段的值种类必须为 '引用'");
                }
            } else {
                TypeRef fTypeRef = fDef.type();
                String ft = fTypeRef.format();
                if (DEF_TYPES.contains(ft)) {
                    if (vk != ValueKind.DEF_DATA) {
                        throw new InstException(InstErrorCode.FIELD_VALUE_INVALID, "定义字段的值种类必须为 '定义数据'");
                    }
                    InstanceRow child = ctx.findCompositeByIdent(er.childInstanceId());
                    if (child == null
                            || child.voided
                            || !Objects.equals(child.parentRowId, inst.rowId)
                            || !fld.equals(child.parentFieldIdent)
                            || child.itemSeq != null
                            || !ft.equals(ctx.typeInfoByVersionId.get(child.typeVersionId).typeName())) {
                        throw new InstException(
                                InstErrorCode.FIELD_VALUE_INVALID,
                                "定义数据 child_instance_id 归属或状态不合法: " + er.childInstanceId()
                        );
                    }
                    childRowIdForItem = child.rowId;
                } else if (!(fTypeRef instanceof DynamicFieldTypeRef) && !BUILTIN_LITERAL_TYPES.contains(ft)) {
                    if (vk != ValueKind.COMPOSITE) {
                        throw new InstException(InstErrorCode.FIELD_VALUE_INVALID, "复合字段的值种类必须为 '下层实例'");
                    }
                    Integer expectedSeq = isList ? seqI : null;
                    InstanceRow child = ctx.findCompositeByIdent(er.childInstanceId());
                    if (child == null
                            || child.voided
                            || !Objects.equals(child.parentRowId, inst.rowId)
                            || !fld.equals(child.parentFieldIdent)
                            || !Objects.equals(child.itemSeq, expectedSeq)
                            || !ft.equals(ctx.typeInfoByVersionId.get(child.typeVersionId).typeName())) {
                        throw new InstException(
                                InstErrorCode.FIELD_VALUE_INVALID,
                                "下层实例 child_instance_id 归属或状态不合法: " + er.childInstanceId()
                        );
                    }
                    childRowIdForItem = child.rowId;
                } else if (BUILTIN_LITERAL_TYPES.contains(ft)) {
                    if (vk != ValueKind.LITERAL) {
                        throw new InstException(InstErrorCode.FIELD_VALUE_INVALID, "值字段的值种类必须为 '字面量'");
                    }
                    boolean allowQuotes = isLanguageRawTextField(hostTypeInfo.typeName(), fld);
                    if (!isBuiltinLiteralValueValid(ft, er.value(), allowQuotes)) {
                        throw new InstException(
                                InstErrorCode.FIELD_VALUE_INVALID,
                                "字面量不符合 " + ft + " 规范写法: " + er.value()
                        );
                    }
                } else if ("def/core/value_type_def".equals(hostTypeInfo.typeName()) && "{base}".equals(ft)) {
                    if (vk != ValueKind.LITERAL) {
                        throw new InstException(InstErrorCode.FIELD_VALUE_INVALID, "{base} 字段的值种类必须为 '字面量'");
                    }
                    String baseVal = extractSingleLiteralValue(inst, "base");
                    if (baseVal == null || !SIX_VALUE_BUILTINS.contains(baseVal)) {
                        throw new InstException(
                                InstErrorCode.FIELD_VALUE_INVALID,
                                "写入 {base} 子字段前 base 尚未设为 6 种内置值类型"
                        );
                    }
                    if (!isBuiltinLiteralValueValid(baseVal, er.value(), false)) {
                        throw new InstException(
                                InstErrorCode.FIELD_VALUE_INVALID,
                                "字面量不符合 base (" + baseVal + ") 规范写法: " + er.value()
                        );
                    }
                } else {
                    DynamicFieldTypeRef dynRef = (DynamicFieldTypeRef) fTypeRef;
                    if (hostTypeInfo.finalizedEntry() == null || vk != ValueKind.LITERAL) {
                        throw new InstException(
                                InstErrorCode.FIELD_VALUE_INVALID,
                                "动态字段非动态值类型或值种类不是 '字面量'"
                        );
                    }
                    String dynBase = resolveRuntimeDynamicValueBase(
                            ctx,
                            catalog,
                            inst,
                            hostTypeInfo,
                            fIdx,
                            dynRef.path(),
                            true
                    );
                    if (dynBase == null || !isBuiltinLiteralValueValid(dynBase, er.value(), false)) {
                        throw new InstException(
                                InstErrorCode.FIELD_VALUE_INVALID,
                                "动态值类型定义尚未就绪或字面量不合规范: " + er.value()
                        );
                    }
                }
            }
            resolvedChildRowIds.add(childRowIdForItem);
        }

        // 第 3 层 ⑤：REFERENCE_TARGET_INVALID（R3 与 G2 链式引用逐跳及宿主父实例未作废无环核验）
        List<Long> resolvedRefRowIds = new ArrayList<>(erInputs.size());
        for (ExtractionInput er : erInputs) {
            if (er.valueKind() == ValueKind.REF) {
                if (!validateReferenceTarget(ctx, catalog, inst, hostTypeInfo, fDef, er.refTargetId(), true)) {
                    throw new InstException(
                            InstErrorCode.REFERENCE_TARGET_INVALID,
                            "引用目标不存在、不匹配或违反 G2（含已作废节点）: " + er.refTargetId()
                    );
                }
                resolvedRefRowIds.add(ctx.findAnyByIdent(er.refTargetId()).rowId);
            } else {
                resolvedRefRowIds.add(null);
            }
        }

        // 第 3 层 ⑥：出处 basis_positions 同执行可解析性与 materials 存在性/边界
        List<List<BasisRef>> resolvedBasisPerItem = new ArrayList<>(erInputs.size());
        List<List<ResolvedMaterialSlice>> resolvedMatsPerItem = new ArrayList<>(erInputs.size());
        for (ExtractionInput er : erInputs) {
            SourceInput src = er.source();
            List<BasisRef> bRefs = new ArrayList<>();
            if (src.kind() == ValueSourceKind.INFERENCE) {
                List<String> bps = src.basisPositions() == null ? List.of() : src.basisPositions();
                for (String bp : bps) {
                    BasisRef rb = resolveBasisPositionInExec(ctx, bp);
                    if (rb == null) {
                        throw new InstException(
                                InstErrorCode.FIELD_VALUE_INVALID,
                                "推断依据位置在本执行中无法解析: " + bp
                        );
                    }
                    bRefs.add(rb);
                }
            }
            List<MaterialPosition> parsedSrcMats = parseMaterialPositions(src.materials());
            List<ResolvedMaterialSlice> matSlices = resolveMaterialsInExecution(parsedSrcMats, ctx.docByNo);
            resolvedBasisPerItem.add(bRefs);
            resolvedMatsPerItem.add(matSlices);
        }

        // 第 3 层 ⑦：列宽检查与列表项标识分配（STORAGE_CONFLICT 整事务回滚零标识消耗）
        if (input.status() == FieldStatus.MISSING_TEMP) {
            if (input.providedBy().length() > MAX_MISSING_META_LENGTH
                    || input.provideWhen().length() > MAX_MISSING_META_LENGTH) {
                throw new InstException(InstErrorCode.STORAGE_CONFLICT, "字段暂缺提供人或时间超过 255 列宽上限");
            }
        }
        for (int i = 0; i < erInputs.size(); i++) {
            ExtractionInput er = erInputs.get(i);
            if (er.status() == FieldStatus.MISSING_TEMP) {
                if (er.providedBy().length() > MAX_MISSING_META_LENGTH
                        || er.provideWhen().length() > MAX_MISSING_META_LENGTH) {
                    throw new InstException(InstErrorCode.STORAGE_CONFLICT, "提取结果暂缺提供人或时间超过 255 列宽上限");
                }
            }
            if (er.valueKind() == ValueKind.LITERAL && er.value().length() > MAX_LITERAL_VALUE_LENGTH) {
                throw new InstException(InstErrorCode.STORAGE_CONFLICT, "字面量值超过 4000 列宽上限");
            }
            for (BasisRef bRef : resolvedBasisPerItem.get(i)) {
                if (bRef.fieldIdent() != null && bRef.fieldIdent().length() > MAX_FIELD_IDENT_LENGTH) {
                    throw new InstException(InstErrorCode.STORAGE_CONFLICT, "推断依据字段标识符超过 64 列宽上限");
                }
            }
        }

        boolean needLeafAlloc = isList
                && !erInputs.isEmpty()
                && (erInputs.get(0).valueKind() == ValueKind.LITERAL || erInputs.get(0).valueKind() == ValueKind.REF);
        List<Long> allocatedLeafRowIds = new ArrayList<>();
        if (needLeafAlloc) {
            if (fld.length() > MAX_FIELD_IDENT_LENGTH) {
                throw new InstException(InstErrorCode.STORAGE_CONFLICT, "列表字段标识符超过 64 列宽上限: " + fld);
            }
            List<String> leafIdents = allocateUnboundedInstanceIdents(conn, erInputs.size());
            for (int i = 0; i < leafIdents.size(); i++) {
                long leafRowId = insertListItemLeafRow(
                        conn,
                        leafIdents.get(i),
                        exec.rowId(),
                        inst.rowId,
                        fld,
                        i + 1
                );
                allocatedLeafRowIds.add(leafRowId);
            }
        }

        // 单值字面量或单值引用字段重试覆写时，替换该字段旧提取结果及出处
        if (!isList && !curField.values.isEmpty()) {
            deleteFieldValuesAndSources(conn, curField);
        }

        updateFieldStateRow(
                conn,
                curField.rowId,
                input.status(),
                input.status() == FieldStatus.MISSING_TEMP ? input.providedBy() : null,
                input.status() == FieldStatus.MISSING_TEMP ? input.provideWhen() : null
        );

        for (int i = 0; i < erInputs.size(); i++) {
            int seqI = i + 1;
            ExtractionInput er = erInputs.get(i);
            ValueKind vk = er.valueKind();
            Long listItemRowId = null;
            if (isList) {
                listItemRowId = vk == ValueKind.COMPOSITE
                        ? resolvedChildRowIds.get(i)
                        : allocatedLeafRowIds.get(i);
            }
            long fvRowId = insertFieldValueRow(
                    conn,
                    curField.rowId,
                    seqI,
                    listItemRowId,
                    vk,
                    vk == ValueKind.LITERAL ? er.value() : null,
                    (vk == ValueKind.COMPOSITE || vk == ValueKind.DEF_DATA) ? resolvedChildRowIds.get(i) : null,
                    vk == ValueKind.REF ? resolvedRefRowIds.get(i) : null,
                    er.source().kind(),
                    er.status(),
                    er.status() == FieldStatus.MISSING_TEMP ? er.providedBy() : null,
                    er.status() == FieldStatus.MISSING_TEMP ? er.provideWhen() : null
            );
            insertValueSourceRows(conn, fvRowId, resolvedBasisPerItem.get(i), resolvedMatsPerItem.get(i));
        }

        ExecutionRuntimeContext updatedCtx = loadExecutionRuntimeContext(conn, catalog, exec);
        return buildCompositeSnapshot(updatedCtx, updatedCtx.instancesById.get(inst.rowId));
    }

    // =========================================================================
    // 5. inst.complete
    // =========================================================================

    public InstanceSnapshot complete(String instanceId) {
        // 第 2 层：instance_id
        requireInstanceIdLexical(instanceId);

        TargetImmutableHeader header = precheckCompositeTargetReadOnly(instanceId);

        return JdbcTransactions.write(dataSource, conn -> {
            // 写事务首条 SQL 直接排他锁定所属 run_execution
            ExecutionHeader exec = lockExecutionById(conn, header.executionRowId());
            return executeCompleteLocked(conn, exec, header.instanceRowId(), instanceId);
        });
    }

    /**
     * 在已按主键排他锁定所属 {@code run_execution} 的同一写事务连接上将未作废复合实例置为 {@code COMPLETED}（已完成）。
     */
    public InstanceSnapshot completeOnConnection(
            Connection conn,
            long lockedExecutionRowId,
            String instanceId
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        requireInstanceIdLexical(instanceId);
        ResolvedCompositeOnConnection resolved = resolveCompositeTargetOnConnection(
                conn, lockedExecutionRowId, instanceId
        );
        return executeCompleteLocked(conn, resolved.exec(), resolved.instanceRowId(), instanceId);
    }

    private static InstanceSnapshot executeCompleteLocked(
            Connection conn,
            ExecutionHeader exec,
            long targetInstanceRowId,
            String instanceId
    ) throws SQLException {
        JdbcTypeCatalog catalog = JdbcTypeCatalog.onConnection(conn).withoutDrafts();

        InstanceRow inst = loadSingleInstanceForUpdate(conn, targetInstanceRowId);
        if (inst == null || inst.nodeKind != InstanceNodeKind.COMPOSITE) {
            throw new InstException(InstErrorCode.INSTANCE_NOT_FOUND, "未找到目标复合实例: " + instanceId);
        }
        if (inst.status == InstanceStatus.COMPLETED || inst.voided) {
            throw new InstException(
                    InstErrorCode.INSTANCE_IMMUTABLE,
                    "已完成或已作废的实例不能再次标记完成: " + instanceId
            );
        }

        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE run_instance SET status = ?, completed_at = CURRENT_TIMESTAMP WHERE id = ?")) {
            ps.setString(1, InstanceStatus.COMPLETED.code());
            ps.setLong(2, inst.rowId);
            ps.executeUpdate();
        }

        ExecutionRuntimeContext ctx = loadExecutionRuntimeContext(conn, catalog, exec);
        return buildCompositeSnapshot(ctx, ctx.instancesById.get(inst.rowId));
    }

    // =========================================================================
    // 6. inst.void_subtree
    // =========================================================================

    public VoidSubtreeResult voidSubtree(String instanceId, String reason, String voidedBy) {
        // 第 2 层：① instance_id -> ② reason -> ③ voided_by（含自指拦截先于存在性检查）
        requireInstanceIdLexical(instanceId);
        if (!isPlainTextValid(reason, false)) {
            throw new InstException(InstErrorCode.FORMAT_VALUE_INVALID, "作废原因必须为合法普通文本");
        }
        if (voidedBy != null) {
            requireInstanceIdLexical(voidedBy);
            if (voidedBy.equals(instanceId)) {
                throw new InstException(InstErrorCode.FORMAT_VALUE_INVALID, "voided_by 不能指向被作废实例自身: " + voidedBy);
            }
        }

        TargetImmutableHeader header = precheckCompositeTargetReadOnly(instanceId);

        return JdbcTransactions.write(dataSource, conn -> {
            // 写事务首条 SQL 直接按主键排他锁定所属 run_execution
            ExecutionHeader exec = lockExecutionById(conn, header.executionRowId());
            loadSingleInstanceForUpdate(conn, header.instanceRowId());
            JdbcTypeCatalog catalog = JdbcTypeCatalog.onConnection(conn).withoutDrafts();

            List<InstanceRow> execInstances = loadInstancesOfExecution(conn, exec.rowId());
            Map<Long, InstanceRow> byId = new LinkedHashMap<>(execInstances.size());
            Map<String, InstanceRow> byIdent = new HashMap<>(execInstances.size());
            for (InstanceRow row : execInstances) {
                byId.put(row.rowId, row);
                byIdent.put(row.ident, row);
            }

            InstanceRow target = byId.get(header.instanceRowId());
            if (target == null || target.nodeKind != InstanceNodeKind.COMPOSITE) {
                throw new InstException(InstErrorCode.INSTANCE_NOT_FOUND, "未找到目标复合实例: " + instanceId);
            }
            if (target.voided) {
                throw new InstException(InstErrorCode.INSTANCE_ALREADY_VOIDED, "目标实例已处于作废状态: " + instanceId);
            }

            Set<Long> subtreeRowIds = computeSubtreeRowIds(execInstances, target.rowId);

            Long voidedByRowId = null;
            if (voidedBy != null) {
                if (voidedBy.length() > MAX_IDENT_LENGTH) {
                    throw new InstException(InstErrorCode.INSTANCE_NOT_FOUND, "未找到 voided_by 复合实例: " + voidedBy);
                }
                InstanceRow vbyInExec = byIdent.get(voidedBy);
                if (vbyInExec != null) {
                    if (vbyInExec.nodeKind != InstanceNodeKind.COMPOSITE) {
                        throw new InstException(InstErrorCode.INSTANCE_NOT_FOUND, "voided_by 不是复合实例: " + voidedBy);
                    }
                    if (vbyInExec.voided || subtreeRowIds.contains(vbyInExec.rowId)) {
                        throw new InstException(
                                InstErrorCode.FORMAT_VALUE_INVALID,
                                "voided_by 不能为已作废实例或位于本次待作废子树内: " + voidedBy
                        );
                    }
                    voidedByRowId = vbyInExec.rowId;
                } else {
                    // 不在本执行内：区分在全库不存在/非 COMPOSITE（INSTANCE_NOT_FOUND）与跨执行存在（FORMAT_VALUE_INVALID）
                    if (existsCompositeInstanceReadUnlocked(conn, voidedBy)) {
                        throw new InstException(
                                InstErrorCode.FORMAT_VALUE_INVALID,
                                "voided_by 必须属于同一执行: " + voidedBy
                        );
                    }
                    throw new InstException(InstErrorCode.INSTANCE_NOT_FOUND, "未找到 voided_by 复合实例: " + voidedBy);
                }
            }

            if (reason.length() > MAX_VOID_REASON_LENGTH) {
                throw new InstException(InstErrorCode.STORAGE_CONFLICT, "作废原因超过 255 列宽上限");
            }

            List<String> voidedIds = new ArrayList<>();
            String updateSql = """
                    UPDATE run_instance
                    SET voided = 1,
                        active_marker = NULL,
                        void_reason = ?,
                        voided_by_instance_id = ?,
                        voided_at = CURRENT_TIMESTAMP
                    WHERE id = ?
                    """;
            try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                for (InstanceRow row : execInstances) {
                    // 严格按 R2 仅更新原本 voided = 0 的子树行，保留此前已作废后代的原 void_reason/voided_by/voided_at 不变
                    if (subtreeRowIds.contains(row.rowId) && !row.voided) {
                        lockRowByPkForUpdate(conn, "run_instance", row.rowId);
                        ps.setString(1, reason);
                        if (voidedByRowId != null) {
                            ps.setLong(2, voidedByRowId);
                        } else {
                            ps.setNull(2, Types.BIGINT);
                        }
                        ps.setLong(3, row.rowId);
                        executeUpdateTranslatingStorageConflict(ps);
                        voidedIds.add(row.ident);
                    }
                }
            }

            ExecutionRuntimeContext updatedCtx = loadExecutionRuntimeContext(conn, catalog, exec);
            InstanceSnapshot rootVoided = buildCompositeSnapshot(updatedCtx, updatedCtx.instancesById.get(target.rowId));
            return new VoidSubtreeResult(voidedIds, rootVoided);
        });
    }

    // =========================================================================
    // 6b. 步骤 5.6 重新生成单连接底层辅助（仅作用于已持有 run_execution FOR UPDATE 锁的同一 Connection）
    // =========================================================================

    /**
     * 重新生成新建起点复合实例的主键与分配标识。
     */
    public record RegeneratedStartInstance(long rowId, String ident) {
        public RegeneratedStartInstance {
            Objects.requireNonNull(ident, "ident");
        }
    }

    /**
     * 将同一执行下未作废且处于 {@code COMPLETED} 的复合实例回退为 {@code PROCESSING}（同步置 {@code completed_at = NULL}
     * 以满足 {@code chk_run_instance_status}）。若目标实例已处于 {@code PROCESSING} 则幂等返回。
     */
    public void reopenCompletedInstanceToProcessingOnConnection(
            Connection conn,
            long lockedExecutionRowId,
            String instanceIdent
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        requireInstanceIdLexical(instanceIdent);
        ResolvedCompositeOnConnection resolved = resolveCompositeTargetOnConnection(
                conn,
                lockedExecutionRowId,
                instanceIdent
        );
        InstanceRow inst = loadSingleInstanceForUpdate(conn, resolved.instanceRowId());
        if (inst == null || inst.nodeKind != InstanceNodeKind.COMPOSITE) {
            throw new InstException(InstErrorCode.INSTANCE_NOT_FOUND, "未找到目标复合实例: " + instanceIdent);
        }
        if (inst.voided) {
            throw new InstException(InstErrorCode.INSTANCE_ALREADY_VOIDED, "已作废实例不能回退为处理中: " + instanceIdent);
        }
        if (inst.status == InstanceStatus.COMPLETED) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE run_instance SET status = ?, completed_at = NULL WHERE id = ?")) {
                ps.setString(1, InstanceStatus.PROCESSING.code());
                ps.setLong(2, inst.rowId);
                executeUpdateTranslatingStorageConflict(ps);
            }
        }
    }

    /**
     * 收集指定节点（复合实例或列表叶子项）及其全部后代，仅对当前 {@code voided == false} 的行置为作废并置
     * {@code active_marker = NULL}（保留此前历史已作废后代的原 {@code void_reason} / {@code voided_by_instance_id}
     * 一字不改，遵守 {@code R2}），按 {@code run_instance.id ASC} 返回本次新置作废的数据库行主键列表。
     */
    public List<Long> voidActiveSubtreeRowsOnConnection(
            Connection conn,
            long lockedExecutionRowId,
            String rootIdent,
            String voidReason,
            Long voidedByInstanceRowId
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        requireInstanceIdLexical(rootIdent);
        if (!isPlainTextValid(voidReason, false)) {
            throw new InstException(InstErrorCode.FORMAT_VALUE_INVALID, "作废原因必须为合法普通文本");
        }
        if (voidReason.length() > MAX_VOID_REASON_LENGTH) {
            throw new InstException(InstErrorCode.STORAGE_CONFLICT, "作废原因超过 255 列宽上限");
        }

        List<InstanceRow> execInstances = loadInstancesOfExecution(conn, lockedExecutionRowId);
        InstanceRow target = null;
        for (InstanceRow row : execInstances) {
            if (rootIdent.equals(row.ident)) {
                target = row;
                break;
            }
        }
        if (target == null) {
            throw new InstException(InstErrorCode.INSTANCE_NOT_FOUND, "未找到待作废实例节点: " + rootIdent);
        }

        Set<Long> subtreeRowIds = computeSubtreeRowIds(execInstances, target.rowId);
        return voidUnvoidedRowsInOrder(conn, execInstances, subtreeRowIds, voidReason, voidedByInstanceRowId);
    }

    /**
     * 为旧起点复合实例（支持根实例、单值复合子实例与复合列表项子实例）在同一执行下分配新全局实例标识，
     * 插入同父槽位、同 {@code type_version_id} 的 {@code PROCESSING} 复合实例行 {@code C'}，原样深拷贝旧实例的全部
     * {@code run_instance_material} 行（含 {@code source_kind}）并初始化全部声明字段为 {@code PENDING}。
     */
    public RegeneratedStartInstance createRegeneratedStartInstanceOnConnection(
            Connection conn,
            long lockedExecutionRowId,
            String oldTargetIdent
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        requireInstanceIdLexical(oldTargetIdent);
        ResolvedCompositeOnConnection resolved = resolveCompositeTargetOnConnection(
                conn,
                lockedExecutionRowId,
                oldTargetIdent
        );
        InstanceRow oldInst = loadSingleInstanceForUpdate(conn, resolved.instanceRowId());
        if (oldInst == null || oldInst.nodeKind != InstanceNodeKind.COMPOSITE || oldInst.typeVersionId == null) {
            throw new InstException(InstErrorCode.INSTANCE_NOT_FOUND, "未找到旧起点复合实例: " + oldTargetIdent);
        }

        JdbcTypeCatalog catalog = JdbcTypeCatalog.onConnection(conn).withoutDrafts();
        CompositeTypeInfo typeInfo = loadCompositeTypeInfo(conn, catalog, oldInst.typeVersionId);

        String newIdent = allocateOneInstanceIdent(conn);
        long newRowId = insertCompositeInstanceRow(
                conn,
                newIdent,
                lockedExecutionRowId,
                oldInst.parentRowId,
                oldInst.parentFieldIdent,
                oldInst.itemSeq,
                oldInst.typeVersionId
        );

        record RawMaterialCopyRow(int seq, long docRowId, Integer startPos, Integer endPos, String sourceKind) {
        }
        List<RawMaterialCopyRow> oldMaterials = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT seq, material_doc_id, start_pos, end_pos, source_kind "
                        + "FROM run_instance_material WHERE instance_id = ? ORDER BY seq ASC")) {
            ps.setLong(1, oldInst.rowId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    int seq = rs.getInt(1);
                    long docRowId = rs.getLong(2);
                    int sPos = rs.getInt(3);
                    Integer startPos = rs.wasNull() ? null : sPos;
                    int ePos = rs.getInt(4);
                    Integer endPos = rs.wasNull() ? null : ePos;
                    String srcKind = rs.getString(5);
                    oldMaterials.add(new RawMaterialCopyRow(seq, docRowId, startPos, endPos, srcKind));
                }
            }
        }
        if (!oldMaterials.isEmpty()) {
            String insertMatSql = """
                    INSERT INTO run_instance_material (
                        instance_id, seq, material_doc_id, start_pos, end_pos, source_kind
                    ) VALUES (?, ?, ?, ?, ?, ?)
                    """;
            try (PreparedStatement ps = conn.prepareStatement(insertMatSql)) {
                for (RawMaterialCopyRow mat : oldMaterials) {
                    ps.setLong(1, newRowId);
                    ps.setInt(2, mat.seq());
                    ps.setLong(3, mat.docRowId());
                    if (mat.startPos() != null) {
                        ps.setInt(4, mat.startPos());
                        ps.setInt(5, mat.endPos());
                    } else {
                        ps.setNull(4, Types.INTEGER);
                        ps.setNull(5, Types.INTEGER);
                    }
                    ps.setString(6, mat.sourceKind());
                    executeUpdateTranslatingStorageConflict(ps);
                }
            }
        }

        insertInitialFieldStates(conn, newRowId, typeInfo.typeDef());
        return new RegeneratedStartInstance(newRowId, newIdent);
    }

    /**
     * 在处于 {@code PROCESSING} 的紧邻父实例 {@code P1} 上原地换绑单值复合字段或复合列表指定 {@code item_seq} 槽位至新子实例
     *（保留原 {@code source_kind} 与 {@code run_value_source} 出处不变，恢复该槽位为 {@code CONFIRMED} 并清空受阻/暂缺列，
     * 对列表字段按全量项 {@link FieldStatus#aggregationRank()} 重新聚合写回 {@code run_field_state}）。
     */
    public void rebindParentFieldToRegeneratedChildOnConnection(
            Connection conn,
            long lockedExecutionRowId,
            String parentIdent,
            String parentFieldIdent,
            Integer itemSeq,
            long newChildRowId
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        requireInstanceIdLexical(parentIdent);
        Objects.requireNonNull(parentFieldIdent, "parentFieldIdent");
        ResolvedCompositeOnConnection resolved = resolveCompositeTargetOnConnection(
                conn,
                lockedExecutionRowId,
                parentIdent
        );
        InstanceRow parentRow = loadSingleInstanceForUpdate(conn, resolved.instanceRowId());
        if (parentRow == null || parentRow.voided || parentRow.status != InstanceStatus.PROCESSING) {
            throw new InstException(
                    InstErrorCode.INSTANCE_IMMUTABLE,
                    "父实例未处于未作废处理中状态: " + parentIdent
            );
        }

        long fieldStateRowId;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM run_field_state WHERE instance_id = ? AND field_ident = ? FOR UPDATE")) {
            ps.setLong(1, parentRow.rowId);
            ps.setString(2, parentFieldIdent);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new InstException(
                            InstErrorCode.FIELD_NOT_DECLARED,
                            "父实例未声明字段: " + parentFieldIdent
                    );
                }
                fieldStateRowId = rs.getLong(1);
            }
        }

        if (itemSeq == null) {
            long fvRowId;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id FROM run_field_value WHERE field_state_id = ? FOR UPDATE")) {
                ps.setLong(1, fieldStateRowId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new IllegalStateException(
                                "父实例单值复合字段缺少已落表 run_field_value: " + parentIdent + "." + parentFieldIdent
                        );
                    }
                    fvRowId = rs.getLong(1);
                }
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE run_field_value
                    SET child_instance_id = ?,
                        item_status = ?,
                        blocked_by_problem_id = NULL,
                        missing_provided_by = NULL,
                        missing_provide_when = NULL
                    WHERE id = ?
                    """)) {
                ps.setLong(1, newChildRowId);
                ps.setString(2, FieldStatus.CONFIRMED.code());
                ps.setLong(3, fvRowId);
                executeUpdateTranslatingStorageConflict(ps);
            }
            updateFieldStateRow(conn, fieldStateRowId, FieldStatus.CONFIRMED, null, null);
            return;
        }

        long slotFvRowId;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM run_field_value WHERE field_state_id = ? AND item_seq = ? FOR UPDATE")) {
            ps.setLong(1, fieldStateRowId);
            ps.setInt(2, itemSeq);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException(
                            "父实例复合列表字段缺少对应 item_seq=" + itemSeq + " 的 run_field_value: "
                                    + parentIdent + "." + parentFieldIdent
                    );
                }
                slotFvRowId = rs.getLong(1);
            }
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE run_field_value
                SET list_item_instance_id = ?,
                    child_instance_id = ?,
                    item_status = ?,
                    blocked_by_problem_id = NULL,
                    missing_provided_by = NULL,
                    missing_provide_when = NULL
                WHERE id = ?
                """)) {
            ps.setLong(1, newChildRowId);
            ps.setLong(2, newChildRowId);
            ps.setString(3, FieldStatus.CONFIRMED.code());
            ps.setLong(4, slotFvRowId);
            executeUpdateTranslatingStorageConflict(ps);
        }

        FieldStatus bestStatus = FieldStatus.CONFIRMED;
        int bestRank = -1;
        Long bestBlockedProblemRowId = null;
        String bestProvidedBy = null;
        String bestProvideWhen = null;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT item_status, blocked_by_problem_id, missing_provided_by, missing_provide_when
                FROM run_field_value
                WHERE field_state_id = ?
                ORDER BY item_seq ASC
                """)) {
            ps.setLong(1, fieldStateRowId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    FieldStatus itemSt = FieldStatus.fromCode(rs.getString(1));
                    long rawProbId = rs.getLong(2);
                    Long itemBlockedProbId = rs.wasNull() ? null : rawProbId;
                    String itemProvidedBy = rs.getString(3);
                    String itemProvideWhen = rs.getString(4);
                    int rank = itemSt.aggregationRank();
                    if (rank > bestRank) {
                        bestRank = rank;
                        bestStatus = itemSt;
                        bestBlockedProblemRowId = itemSt == FieldStatus.BLOCKED ? itemBlockedProbId : null;
                        bestProvidedBy = itemSt == FieldStatus.MISSING_TEMP ? itemProvidedBy : null;
                        bestProvideWhen = itemSt == FieldStatus.MISSING_TEMP ? itemProvideWhen : null;
                    }
                }
            }
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE run_field_state
                SET status = ?,
                    blocked_by_problem_id = ?,
                    missing_provided_by = ?,
                    missing_provide_when = ?,
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = ?
                """)) {
            ps.setString(1, bestStatus.code());
            if (bestBlockedProblemRowId != null) {
                ps.setLong(2, bestBlockedProblemRowId);
            } else {
                ps.setNull(2, Types.BIGINT);
            }
            if (bestProvidedBy != null) {
                ps.setString(3, bestProvidedBy);
                ps.setString(4, bestProvideWhen);
            } else {
                ps.setNull(3, Types.VARCHAR);
                ps.setNull(4, Types.VARCHAR);
            }
            ps.setLong(5, fieldStateRowId);
            executeUpdateTranslatingStorageConflict(ps);
        }
    }

    /**
     * 将宿主实例受依赖传播波及字段下已落地的旧复合子实例子树及旧 {@code LIST_ITEM_LEAF} 节点中原本未作废的行置为作废，
     * 清空该字段的 {@code run_value_source} 与 {@code run_field_value} 行并将 {@code run_field_state} 重置为 {@code PENDING}，
     * 返回本次新置作废的 {@code run_instance.id} 列表。
     */
    public List<Long> voidAndResetFieldForPropagationOnConnection(
            Connection conn,
            long lockedExecutionRowId,
            String hostInstanceIdent,
            String fieldIdent,
            String voidReason,
            Long voidedByInstanceRowId
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        requireInstanceIdLexical(hostInstanceIdent);
        Objects.requireNonNull(fieldIdent, "fieldIdent");
        if (!isPlainTextValid(voidReason, false)) {
            throw new InstException(InstErrorCode.FORMAT_VALUE_INVALID, "作废原因必须为合法普通文本");
        }
        if (voidReason.length() > MAX_VOID_REASON_LENGTH) {
            throw new InstException(InstErrorCode.STORAGE_CONFLICT, "作废原因超过 255 列宽上限");
        }

        ResolvedCompositeOnConnection resolved = resolveCompositeTargetOnConnection(
                conn,
                lockedExecutionRowId,
                hostInstanceIdent
        );
        JdbcTypeCatalog catalog = JdbcTypeCatalog.onConnection(conn).withoutDrafts();
        ExecutionRuntimeContext ctx = loadExecutionRuntimeContext(conn, catalog, resolved.exec());
        InstanceRow hostRow = ctx.instancesById.get(resolved.instanceRowId());
        if (hostRow == null || hostRow.voided || hostRow.status != InstanceStatus.PROCESSING) {
            throw new InstException(
                    InstErrorCode.INSTANCE_IMMUTABLE,
                    "宿主实例未处于未作废处理中状态: " + hostInstanceIdent
            );
        }
        FieldStateRow curField = hostRow.fieldsByIdent.get(fieldIdent);
        if (curField == null) {
            throw new InstException(InstErrorCode.FIELD_NOT_DECLARED, "未声明字段: " + fieldIdent);
        }

        Set<Long> unionSubtreeRowIds = new HashSet<>();
        if (curField.quantity != Quantity.LIST) {
            for (FieldValueRow fv : curField.values) {
                if ((fv.valueKind == ValueKind.COMPOSITE || fv.valueKind == ValueKind.DEF_DATA)
                        && fv.childRowId != null) {
                    unionSubtreeRowIds.addAll(computeSubtreeRowIds(ctx.orderedInstances, fv.childRowId));
                }
            }
        } else {
            for (FieldValueRow fv : curField.values) {
                if ((fv.valueKind == ValueKind.COMPOSITE || fv.valueKind == ValueKind.DEF_DATA)
                        && fv.childRowId != null) {
                    unionSubtreeRowIds.addAll(computeSubtreeRowIds(ctx.orderedInstances, fv.childRowId));
                } else if (fv.listItemRowId != null) {
                    unionSubtreeRowIds.addAll(computeSubtreeRowIds(ctx.orderedInstances, fv.listItemRowId));
                }
            }
        }

        List<Long> newlyVoided = unionSubtreeRowIds.isEmpty()
                ? List.of()
                : voidUnvoidedRowsInOrder(
                        conn,
                        ctx.orderedInstances,
                        unionSubtreeRowIds,
                        voidReason,
                        voidedByInstanceRowId
                );

        lockRowByPkForUpdate(conn, "run_field_state", curField.rowId);
        if (!curField.values.isEmpty()) {
            deleteFieldValuesAndSources(conn, curField);
        }
        updateFieldStateRow(conn, curField.rowId, FieldStatus.PENDING, null, null);
        return newlyVoided;
    }

    /**
     * 对本次新置作废的全部节点幂等回填 {@code voided_by_instance_id = newTargetRowId}，
     * 并按 {@code run_instance.id ASC} 顺序查询返回对应的实例标识列表 {@code voided_ids}。
     */
    public List<String> backfillVoidedByAndListIdentsOrderedOnConnection(
            Connection conn,
            long lockedExecutionRowId,
            Collection<Long> newlyVoidedRowIds,
            long newTargetRowId
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        if (newlyVoidedRowIds == null || newlyVoidedRowIds.isEmpty()) {
            return List.of();
        }
        Set<Long> uniqueIds = new LinkedHashSet<>(newlyVoidedRowIds);
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE run_instance SET voided_by_instance_id = ? WHERE id = ? AND execution_id = ? AND voided = 1")) {
            for (Long rowId : uniqueIds) {
                ps.setLong(1, newTargetRowId);
                ps.setLong(2, rowId);
                ps.setLong(3, lockedExecutionRowId);
                executeUpdateTranslatingStorageConflict(ps);
            }
        }

        List<String> orderedIdents = new ArrayList<>(uniqueIds.size());
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, ident FROM run_instance WHERE execution_id = ? ORDER BY id ASC")) {
            ps.setLong(1, lockedExecutionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long rowId = rs.getLong(1);
                    if (uniqueIds.contains(rowId)) {
                        orderedIdents.add(rs.getString(2));
                    }
                }
            }
        }
        return List.copyOf(orderedIdents);
    }

    private static List<Long> voidUnvoidedRowsInOrder(
            Connection conn,
            List<InstanceRow> orderedExecInstances,
            Set<Long> targetRowIds,
            String voidReason,
            Long voidedByInstanceRowId
    ) throws SQLException {
        List<Long> newlyVoidedRowIds = new ArrayList<>();
        String updateSql = """
                UPDATE run_instance
                SET voided = 1,
                    active_marker = NULL,
                    void_reason = ?,
                    voided_by_instance_id = ?,
                    voided_at = CURRENT_TIMESTAMP
                WHERE id = ? AND voided = 0
                """;
        try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
            for (InstanceRow row : orderedExecInstances) {
                if (targetRowIds.contains(row.rowId) && !row.voided) {
                    lockRowByPkForUpdate(conn, "run_instance", row.rowId);
                    ps.setString(1, voidReason);
                    if (voidedByInstanceRowId != null) {
                        ps.setLong(2, voidedByInstanceRowId);
                    } else {
                        ps.setNull(2, Types.BIGINT);
                    }
                    ps.setLong(3, row.rowId);
                    int updated = executeUpdateTranslatingStorageConflictReturningCount(ps);
                    if (updated > 0) {
                        newlyVoidedRowIds.add(row.rowId);
                    }
                }
            }
        }
        return List.copyOf(newlyVoidedRowIds);
    }

    private static int executeUpdateTranslatingStorageConflictReturningCount(PreparedStatement ps) throws SQLException {
        try {
            return ps.executeUpdate();
        } catch (SQLException ex) {
            if (DbConstraintClassifier.isValueTooLong(ex)
                    || DbConstraintClassifier.extractConstraintName(ex)
                            .filter("uk_run_instance_active_list_item"::equals)
                            .isPresent()) {
                throw new InstException(InstErrorCode.STORAGE_CONFLICT, "数据库写入违反列宽或唯一槽位约束", ex);
            }
            throw ex;
        }
    }

    // =========================================================================
    // 7. inst.get & 全库有序快照导出
    // =========================================================================

    public InstanceSnapshot get(String instanceId) {
        // 第 2 层：instance_id
        requireInstanceIdLexical(instanceId);

        if (instanceId.length() > MAX_IDENT_LENGTH) {
            throw new InstException(InstErrorCode.INSTANCE_NOT_FOUND, "未找到复合实例: " + instanceId);
        }

        return JdbcTransactions.read(dataSource, conn -> {
            TargetImmutableHeader header = findCompositeHeader(conn, instanceId);
            if (header == null) {
                throw new InstException(InstErrorCode.INSTANCE_NOT_FOUND, "未找到复合实例: " + instanceId);
            }
            ExecutionHeader exec = findExecutionById(conn, header.executionRowId());
            if (exec == null) {
                throw new IllegalStateException("实例所属执行不存在: execution_id=" + header.executionRowId());
            }
            JdbcTypeCatalog catalog = JdbcTypeCatalog.onConnection(conn).withoutDrafts();
            ExecutionRuntimeContext ctx = loadExecutionRuntimeContext(conn, catalog, exec);
            InstanceRow target = ctx.instancesById.get(header.instanceRowId());
            if (target == null || target.nodeKind != InstanceNodeKind.COMPOSITE) {
                throw new InstException(InstErrorCode.INSTANCE_NOT_FOUND, "未找到复合实例: " + instanceId);
            }
            return buildCompositeSnapshot(ctx, target);
        });
    }

    /**
     * 在给定连接上校验一组素材位置在本执行中均存在且码点区间不越界
     *（与 {@code createRoot} / {@code createChild} / {@code appendMaterial} / {@code putField} 同源复用）。
     */
    public static void validateMaterialPositionsOnConnection(
            Connection conn,
            long executionRowId,
            List<MaterialPosition> positions
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(positions, "positions");
        Map<Integer, MaterialDocMeta> docByNo = loadMaterialDocsOfExecution(conn, executionRowId);
        resolveMaterialsInExecution(positions, docByNo);
    }

    /**
     * 在给定连接上解析指定执行内已落地列表项节点（沿引用链追到底层非引用项）的最终元素类型全名
     *（唯一权威实现：委托 {@link #resolveUltimateListItemElementType}，支持内置值类型、{@code def/core/value_type_def}
     * 的 {@code {base}}、沿 S16 路径解析的动态值类型 {@code {…}} 以及复合子实例类型）；
     * 若执行不存在、列表项在本执行中不存在、未落地、不合法或不满足 {@code requireActive}，返回 {@code null}。
     */
    public static String resolveUltimateListItemElementTypeOnConnection(
            Connection conn,
            long executionRowId,
            String itemId,
            boolean requireActive
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        if (itemId == null || itemId.length() > MAX_IDENT_LENGTH) {
            return null;
        }
        ExecutionHeader exec = findExecutionById(conn, executionRowId);
        if (exec == null) {
            return null;
        }
        JdbcTypeCatalog catalog = JdbcTypeCatalog.onConnection(conn).withoutDrafts();
        ExecutionRuntimeContext ctx = loadExecutionRuntimeContext(conn, catalog, exec);
        InstanceRow targetRow = ctx.findAnyByIdent(itemId);
        if (targetRow == null) {
            return null;
        }
        return resolveUltimateListItemElementType(ctx, catalog, targetRow, requireActive);
    }

    /**
     * 按 {@code run_instance.id ASC} 顺序读取指定执行下全部 {@code node_kind = 'COMPOSITE'} 的实例快照。
     */
    public static List<InstanceSnapshot> queryCompositeSnapshotsOfExecutionOrdered(
            Connection conn,
            long executionRowId
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        ExecutionHeader exec = findExecutionById(conn, executionRowId);
        if (exec == null) {
            return List.of();
        }
        JdbcTypeCatalog catalog = JdbcTypeCatalog.onConnection(conn).withoutDrafts();
        ExecutionRuntimeContext ctx = loadExecutionRuntimeContext(conn, catalog, exec);
        if (ctx.orderedInstances.isEmpty()) {
            return List.of();
        }
        List<InstanceSnapshot> result = new ArrayList<>();
        for (InstanceRow row : ctx.orderedInstances) {
            if (row.nodeKind == InstanceNodeKind.COMPOSITE) {
                result.add(buildCompositeSnapshot(ctx, row));
            }
        }
        return List.copyOf(result);
    }

    /**
     * 按 {@code run_instance.id ASC} 顺序读取全库所有 {@code node_kind = 'COMPOSITE'} 的实例快照（供状态导出器复用）。
     */
    public static List<InstanceSnapshot> queryAllCompositeSnapshotsOrdered(Connection conn) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Map<Long, ExecutionHeader> execById = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, ident, stage_ident, entry_version_id FROM run_execution ORDER BY id ASC");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ExecutionHeader eh = new ExecutionHeader(
                        rs.getLong(1),
                        rs.getString(2),
                        rs.getString(3),
                        rs.getLong(4)
                );
                execById.put(eh.rowId(), eh);
            }
        }
        if (execById.isEmpty()) {
            return List.of();
        }

        List<Long> orderedCompositeRowIds = new ArrayList<>();
        Set<Long> execIdsWithInstances = new LinkedHashSet<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, execution_id, node_kind FROM run_instance ORDER BY id ASC");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                long rowId = rs.getLong(1);
                long execRowId = rs.getLong(2);
                InstanceNodeKind nk = InstanceNodeKind.fromCode(rs.getString(3));
                execIdsWithInstances.add(execRowId);
                if (nk == InstanceNodeKind.COMPOSITE) {
                    orderedCompositeRowIds.add(rowId);
                }
            }
        }
        if (orderedCompositeRowIds.isEmpty()) {
            return List.of();
        }

        JdbcTypeCatalog catalog = JdbcTypeCatalog.onConnection(conn).withoutDrafts();
        Map<Long, InstanceSnapshot> snapByRowId = new HashMap<>(orderedCompositeRowIds.size());
        for (Long execRowId : execIdsWithInstances) {
            ExecutionHeader eh = execById.get(execRowId);
            if (eh == null) {
                throw new IllegalStateException("run_instance 引用了不存在的 run_execution.id=" + execRowId);
            }
            ExecutionRuntimeContext ctx = loadExecutionRuntimeContext(conn, catalog, eh);
            for (InstanceRow row : ctx.orderedInstances) {
                if (row.nodeKind == InstanceNodeKind.COMPOSITE) {
                    snapByRowId.put(row.rowId, buildCompositeSnapshot(ctx, row));
                }
            }
        }

        List<InstanceSnapshot> result = new ArrayList<>(orderedCompositeRowIds.size());
        for (Long rowId : orderedCompositeRowIds) {
            InstanceSnapshot snap = snapByRowId.get(rowId);
            if (snap == null) {
                throw new IllegalStateException("未能构建实例快照: run_instance.id=" + rowId);
            }
            result.add(snap);
        }
        return List.copyOf(result);
    }

    // =========================================================================
    // 8. 公共词法/字面量校验工具（供状态预置器与能力适配器共用）
    // =========================================================================

    public static boolean isLanguageRawTextField(String hostType, String fieldIdent) {
        return ("def/core/composite_type_def".equals(hostType) && "sentence".equals(fieldIdent))
                || ("def/core/check".equals(hostType) && "content".equals(fieldIdent))
                || ("def/core/argument".equals(hostType) && "value".equals(fieldIdent));
    }

    public static boolean isPlainTextValid(String val, boolean allowQuotes) {
        if (val == null || val.isEmpty()) {
            return false;
        }
        if (!allowQuotes && val.indexOf('"') >= 0) {
            return false;
        }
        if (LexChars.hasControlChar(val)) {
            return false;
        }
        return LexChars.hasNonWhiteSpace(val);
    }

    public static boolean isTypeRefValueValid42(String val) {
        if (val == null || val.isEmpty()) {
            return false;
        }
        try {
            TypeRef.parse(val);
            return true;
        } catch (LexException ignored) {
            // 继续检查是否为无 # 成员的 dyn/... 动态类型身份
        }
        if (val.startsWith("dyn/")) {
            try {
                DefPosition dp = DefPosition.parse(val);
                return dp.member() == null;
            } catch (LexException ignored) {
                return false;
            }
        }
        return false;
    }

    public static boolean isBuiltinLiteralValueValid(String typeName, String val, boolean allowQuotes) {
        if (val == null) {
            return false;
        }
        if ("def/core/text".equals(typeName)) {
            return isPlainTextValid(val, allowQuotes);
        }
        if ("def/core/type_ref".equals(typeName)) {
            return isTypeRefValueValid42(val);
        }
        if (SIX_VALUE_BUILTINS.contains(typeName)) {
            String wireName = typeName.substring("def/core/".length());
            try {
                Literals.parse(LiteralKind.fromWireName(wireName), val);
                return true;
            } catch (LexException ex) {
                return false;
            }
        }
        return false;
    }

    // =========================================================================
    // 9. 第 2 层输入校验辅助方法
    // =========================================================================

    public static void requireExecutionIdLexical(String executionId) {
        if (executionId == null || !LexChars.isInstanceId(executionId)) {
            throw new InstException(InstErrorCode.EXECUTION_ID_INVALID, "执行标识词法不合法: " + executionId);
        }
    }

    public static void requireInstanceIdLexical(String instanceId) {
        if (instanceId == null || !LexChars.isInstanceId(instanceId)) {
            throw new InstException(InstErrorCode.INSTANCE_ID_INVALID, "实例标识词法不合法: " + instanceId);
        }
    }

    public static void requireIdentifierLexical(String ident) {
        if (ident == null || !LexChars.isIdentifier(ident)) {
            throw new InstException(InstErrorCode.IDENTIFIER_INVALID, "字段标识符词法不合法: " + ident);
        }
    }

    public static TypeRef parseStaticOrBuiltinTypeForCreateChild(String type) {
        if (type == null) {
            throw new InstException(InstErrorCode.TYPE_INVALID, "类型名不能为空");
        }
        TypeRef parsed;
        try {
            parsed = TypeRef.parse(type);
        } catch (LexException ex) {
            throw new InstException(InstErrorCode.TYPE_INVALID, "类型名词法不合法: " + type, ex);
        }
        if (parsed instanceof DynamicFieldTypeRef) {
            throw new InstException(InstErrorCode.TYPE_INVALID, "create_child 不接受动态类型路径写法: " + type);
        }
        if (parsed instanceof StaticTypeRef sr && sr.version() == null) {
            throw new InstException(InstErrorCode.TYPE_INVALID, "create_child 静态类型必须携带版本号: " + type);
        }
        return parsed;
    }

    public static MaterialPosition parseSingleMaterialPosition(String pos) {
        if (pos == null) {
            throw new InstException(InstErrorCode.MATERIAL_POSITION_INVALID, "素材位置不能为空");
        }
        try {
            return MaterialPosition.parse(pos);
        } catch (LexException ex) {
            throw new InstException(InstErrorCode.MATERIAL_POSITION_INVALID, "素材位置词法不合法: " + pos, ex);
        }
    }

    private static List<MaterialPosition> parseMaterialPositions(List<String> positions) {
        List<MaterialPosition> out = new ArrayList<>(positions.size());
        for (String pos : positions) {
            out.add(parseSingleMaterialPosition(pos));
        }
        return out;
    }

    private static void validatePutFieldLayer2(PutFieldInput input) {
        // ① instance_id -> ② field
        requireInstanceIdLexical(input.instanceId());
        requireIdentifierLexical(input.field());

        // ③ 字段级 status、暂缺配对、result/items 互斥、待处理无提取结果
        FieldStatus fst = input.status();
        if (fst == null || !fst.isAllowedInStep42Field()) {
            throw new InstException(InstErrorCode.FORMAT_VALUE_INVALID, "步骤 4.2 不允许的字段状态: " + fst);
        }
        if (fst == FieldStatus.MISSING_TEMP) {
            if (!isPlainTextValid(input.providedBy(), false) || !isPlainTextValid(input.provideWhen(), false)) {
                throw new InstException(
                        InstErrorCode.FORMAT_VALUE_INVALID,
                        "暂缺状态必须同时提供合法普通文本 provided_by 与 provide_when"
                );
            }
        } else if (input.providedBy() != null || input.provideWhen() != null) {
            throw new InstException(
                    InstErrorCode.FORMAT_VALUE_INVALID,
                    "非暂缺状态不能携带 provided_by 或 provide_when"
            );
        }
        if (input.hasResult() && input.hasItems()) {
            throw new InstException(InstErrorCode.FORMAT_VALUE_INVALID, "put_field 不能同时传入 result 与 items");
        }
        if (fst == FieldStatus.PENDING
                && (input.hasResult() || (input.hasItems() && input.items() != null && !input.items().isEmpty()))) {
            throw new InstException(InstErrorCode.FORMAT_VALUE_INVALID, "待处理状态不能携带已落地提取结果");
        }

        // ④ result / items[*] 子结构、词法与状态聚合一致性
        if (input.hasItems() && input.items() == null) {
            throw new InstException(InstErrorCode.FORMAT_STRUCTURE_INVALID, "items 必须是数组");
        }
        if (input.hasResult()) {
            ExtractionInput er = input.result();
            validatePutExtractionLayer2(er);
            if (fst != er.status()) {
                throw new InstException(InstErrorCode.FORMAT_VALUE_INVALID, "字段级 status 必须与 result.status 一致");
            }
            if (fst == FieldStatus.MISSING_TEMP
                    && (!input.providedBy().equals(er.providedBy())
                            || !input.provideWhen().equals(er.provideWhen()))) {
                throw new InstException(
                        InstErrorCode.FORMAT_VALUE_INVALID,
                        "字段级暂缺提供人与时间必须与 result 一致"
                );
            }
        } else if (input.hasItems() && !input.items().isEmpty()) {
            for (ExtractionInput er : input.items()) {
                validatePutExtractionLayer2(er);
            }
            ExtractionInput aggItem = null;
            for (ExtractionInput er : input.items()) {
                if (aggItem == null || er.status().aggregationRank() > aggItem.status().aggregationRank()) {
                    aggItem = er;
                }
            }
            if (fst != aggItem.status()) {
                throw new InstException(
                        InstErrorCode.FORMAT_VALUE_INVALID,
                        "非空列表字段级 status 必须与 items 聚合状态一致"
                );
            }
            if (aggItem.status() == FieldStatus.MISSING_TEMP
                    && (!input.providedBy().equals(aggItem.providedBy())
                            || !input.provideWhen().equals(aggItem.provideWhen()))) {
                throw new InstException(
                        InstErrorCode.FORMAT_VALUE_INVALID,
                        "列表聚合为暂缺时，字段级 provided_by 与 provide_when 须与首个暂缺项一致"
                );
            }
        }
    }

    private static void validatePutExtractionLayer2(ExtractionInput er) {
        if (er == null) {
            throw new InstException(InstErrorCode.FORMAT_STRUCTURE_INVALID, "提取结果对象不能为空");
        }
        ValueKind vk = er.valueKind();
        if (vk == null) {
            throw new InstException(InstErrorCode.FORMAT_VALUE_INVALID, "value_kind 不合法");
        }
        if (vk == ValueKind.LITERAL) {
            if (er.value() == null || er.childInstanceId() != null || er.refTargetId() != null) {
                throw new InstException(InstErrorCode.FORMAT_STRUCTURE_INVALID, "字面量提取结果载荷键不匹配");
            }
        } else if (vk == ValueKind.COMPOSITE || vk == ValueKind.DEF_DATA) {
            if (er.childInstanceId() == null || er.value() != null || er.refTargetId() != null) {
                throw new InstException(InstErrorCode.FORMAT_STRUCTURE_INVALID, "下层实例/定义数据载荷键不匹配");
            }
            requireInstanceIdLexical(er.childInstanceId());
        } else {
            if (er.refTargetId() == null || er.value() != null || er.childInstanceId() != null) {
                throw new InstException(InstErrorCode.FORMAT_STRUCTURE_INVALID, "引用提取结果载荷键不匹配");
            }
            requireInstanceIdLexical(er.refTargetId());
        }

        SourceInput src = er.source();
        if (src == null) {
            throw new InstException(InstErrorCode.FORMAT_STRUCTURE_INVALID, "source 对象不能为空");
        }
        if (src.kind() == null) {
            throw new InstException(InstErrorCode.FORMAT_VALUE_INVALID, "source.kind 不合法");
        }
        if (src.materials() == null || src.materials().isEmpty()) {
            throw new InstException(InstErrorCode.FORMAT_STRUCTURE_INVALID, "source.materials 必须为非空数组");
        }
        if (src.kind() != ValueSourceKind.INFERENCE && src.basisPositions() != null) {
            throw new InstException(
                    InstErrorCode.FORMAT_STRUCTURE_INVALID,
                    "仅 source.kind=='推断' 时允许携带 basis_positions"
            );
        }
        if (src.kind() == ValueSourceKind.INFERENCE && src.basisPositions() != null) {
            for (String bp : src.basisPositions()) {
                if (bp == null) {
                    throw new InstException(InstErrorCode.INSTANCE_POSITION_INVALID, "basis_positions 元素不能为空");
                }
                try {
                    InstancePosition.parse(bp);
                } catch (LexException ex) {
                    throw new InstException(
                            InstErrorCode.INSTANCE_POSITION_INVALID,
                            "推断依据实例位置词法不合法: " + bp,
                            ex
                    );
                }
            }
        }
        for (String mp : src.materials()) {
            parseSingleMaterialPosition(mp);
        }

        FieldStatus ist = er.status();
        if (ist == null || !ist.isAllowedInStep42Item()) {
            throw new InstException(InstErrorCode.FORMAT_VALUE_INVALID, "提取结果项 status 不合法: " + ist);
        }
        if (ist == FieldStatus.MISSING_TEMP) {
            if (!isPlainTextValid(er.providedBy(), false) || !isPlainTextValid(er.provideWhen(), false)) {
                throw new InstException(
                        InstErrorCode.FORMAT_VALUE_INVALID,
                        "暂缺提取结果必须同时提供合法普通文本 provided_by 与 provide_when"
                );
            }
        } else if (er.providedBy() != null || er.provideWhen() != null) {
            throw new InstException(
                    InstErrorCode.FORMAT_VALUE_INVALID,
                    "非暂缺提取结果不能携带 provided_by 或 provide_when"
            );
        }
    }

    // =========================================================================
    // 10. R3 位置推导、G2 链式引用核验与 {path} 动态值字段解析
    // =========================================================================

    static String deriveInstancePosition(
            InstanceRow row,
            Map<Long, InstanceRow> instancesById,
            String stageIdent
    ) {
        List<String> segments = new ArrayList<>();
        InstanceRow cur = row;
        Set<Long> visited = new HashSet<>();
        while (cur.parentRowId != null) {
            if (!visited.add(cur.rowId)) {
                throw new IllegalStateException("run_instance 父链存在环: " + cur.ident);
            }
            segments.add(cur.parentFieldIdent + "[" + cur.ident + "]");
            InstanceRow parent = instancesById.get(cur.parentRowId);
            if (parent == null) {
                throw new IllegalStateException("未找到父实例节点: id=" + cur.parentRowId);
            }
            cur = parent;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("inst/").append(stageIdent).append('[').append(cur.ident).append(']');
        for (int i = segments.size() - 1; i >= 0; i--) {
            sb.append('/').append(segments.get(i));
        }
        return sb.toString();
    }

    private static Set<Long> computeSubtreeRowIds(List<InstanceRow> execInstances, long rootRowId) {
        Map<Long, List<Long>> childrenByParent = new HashMap<>();
        for (InstanceRow row : execInstances) {
            if (row.parentRowId != null) {
                childrenByParent.computeIfAbsent(row.parentRowId, k -> new ArrayList<>()).add(row.rowId);
            }
        }
        Set<Long> seen = new HashSet<>();
        Deque<Long> stack = new ArrayDeque<>();
        stack.push(rootRowId);
        while (!stack.isEmpty()) {
            long cur = stack.pop();
            if (!seen.add(cur)) {
                continue;
            }
            for (Long ch : childrenByParent.getOrDefault(cur, List.of())) {
                if (!seen.contains(ch)) {
                    stack.push(ch);
                }
            }
        }
        return seen;
    }

    private static BasisRef resolveBasisPositionInExec(ExecutionRuntimeContext ctx, String posText) {
        InstancePosition parsed;
        try {
            parsed = InstancePosition.parse(posText);
        } catch (LexException ex) {
            return null;
        }
        if (!parsed.stage().equals(ctx.exec.stageIdent())) {
            return null;
        }
        InstanceRow cur = ctx.findCompositeByIdent(parsed.root());
        if (cur == null || cur.parentRowId != null) {
            return null;
        }
        List<PathSegment> path = parsed.path();
        if (path.isEmpty()) {
            return new BasisRef(cur.rowId, null);
        }
        for (int i = 0; i < path.size() - 1; i++) {
            PathSegment seg = path.get(i);
            if (cur.nodeKind != InstanceNodeKind.COMPOSITE || !seg.hasId()) {
                return null;
            }
            InstanceRow nxt = ctx.findAnyByIdent(seg.id());
            if (nxt == null
                    || !Objects.equals(nxt.parentRowId, cur.rowId)
                    || !seg.field().equals(nxt.parentFieldIdent)) {
                return null;
            }
            cur = nxt;
        }
        PathSegment last = path.get(path.size() - 1);
        if (cur.nodeKind != InstanceNodeKind.COMPOSITE) {
            return null;
        }
        if (last.hasId()) {
            InstanceRow nxt = ctx.findAnyByIdent(last.id());
            if (nxt == null
                    || !Objects.equals(nxt.parentRowId, cur.rowId)
                    || !last.field().equals(nxt.parentFieldIdent)) {
                return null;
            }
            return new BasisRef(nxt.rowId, null);
        }
        CompositeTypeInfo typeInfo = ctx.typeInfoByVersionId.get(cur.typeVersionId);
        if (typeInfo == null || findDeclaredField(typeInfo.typeDef(), last.field()) == null) {
            return null;
        }
        return new BasisRef(cur.rowId, last.field());
    }

    private static ChasedListItem chaseRefToUltimateRow(
            ExecutionRuntimeContext ctx,
            InstanceRow itemRow,
            Set<Long> seen,
            boolean requireActive
    ) {
        if (itemRow == null) {
            return null;
        }
        if (!seen.add(itemRow.rowId)) {
            return null;
        }
        if (requireActive && itemRow.voided) {
            return null;
        }
        if (itemRow.parentRowId == null || itemRow.itemSeq == null) {
            return null;
        }
        InstanceRow parent = ctx.instancesById.get(itemRow.parentRowId);
        if (parent == null || parent.nodeKind != InstanceNodeKind.COMPOSITE) {
            return null;
        }
        if (requireActive && parent.voided) {
            return null;
        }
        FieldStateRow pField = parent.fieldsByIdent.get(itemRow.parentFieldIdent);
        if (pField == null || pField.quantity != Quantity.LIST) {
            return null;
        }
        FieldValueRow landed = null;
        for (FieldValueRow fv : pField.values) {
            if (Objects.equals(fv.listItemRowId, itemRow.rowId)) {
                landed = fv;
                break;
            }
        }
        if (landed == null) {
            return null;
        }
        if (landed.valueKind == ValueKind.REF) {
            if (landed.refRowId == null) {
                return null;
            }
            InstanceRow nxt = ctx.instancesById.get(landed.refRowId);
            if (nxt == null) {
                return null;
            }
            return chaseRefToUltimateRow(ctx, nxt, seen, requireActive);
        }
        return new ChasedListItem(itemRow, landed);
    }

    private static String resolveUltimateListItemElementType(
            ExecutionRuntimeContext ctx,
            JdbcTypeCatalog catalog,
            InstanceRow targetRow,
            boolean requireActive
    ) {
        ChasedListItem chased = chaseRefToUltimateRow(ctx, targetRow, new HashSet<>(), requireActive);
        if (chased == null) {
            return null;
        }
        InstanceRow ultRow = chased.row();
        if (ultRow.nodeKind == InstanceNodeKind.COMPOSITE) {
            return ctx.typeInfoByVersionId.get(ultRow.typeVersionId).typeName();
        }
        InstanceRow parent = ctx.instancesById.get(ultRow.parentRowId);
        if (parent == null || parent.nodeKind != InstanceNodeKind.COMPOSITE) {
            return null;
        }
        CompositeTypeInfo pTypeInfo = ctx.typeInfoByVersionId.get(parent.typeVersionId);
        int fIdx = findDeclaredFieldIndex(pTypeInfo.typeDef(), ultRow.parentFieldIdent);
        if (fIdx < 0) {
            return null;
        }
        FieldDef fDef = pTypeInfo.typeDef().fields().get(fIdx);
        if (fDef.type() == null) {
            return null;
        }
        String ft = fDef.type().format();
        if (BUILTIN_LITERAL_TYPES.contains(ft)) {
            return ft;
        }
        if ("def/core/value_type_def".equals(pTypeInfo.typeName()) && "{base}".equals(ft)) {
            return extractSingleLiteralValue(parent, "base");
        }
        if (fDef.type() instanceof DynamicFieldTypeRef dynRef && pTypeInfo.finalizedEntry() != null) {
            return resolveRuntimeDynamicValueBase(
                    ctx,
                    catalog,
                    parent,
                    pTypeInfo,
                    fIdx,
                    dynRef.path(),
                    requireActive
            );
        }
        return null;
    }

    private static String resolveRuntimeDynamicValueBase(
            ExecutionRuntimeContext ctx,
            JdbcTypeCatalog catalog,
            InstanceRow hostInst,
            CompositeTypeInfo hostTypeInfo,
            int fieldIdx,
            List<String> pathSegments,
            boolean requireActive
    ) {
        if (hostTypeInfo.finalizedEntry() == null) {
            return null;
        }
        StaticChecker.FinalizedDynamicFieldSource resolved;
        try {
            resolved = StaticChecker.resolveFinalizedDynamicField(
                    hostTypeInfo.finalizedEntry(),
                    fieldIdx,
                    pathSegments,
                    catalog
            );
        } catch (RuntimeException ex) {
            return null;
        }
        if (resolved.kind() != StaticChecker.DynamicSourceKind.VALUE_DEF) {
            return null;
        }

        InstanceRow curInst = hostInst;
        for (int i = 0; i < pathSegments.size() - 1; i++) {
            String seg = pathSegments.get(i);
            FieldStateRow fState = curInst.fieldsByIdent.get(seg);
            if (fState == null || fState.quantity == Quantity.LIST || fState.values.isEmpty()) {
                return null;
            }
            FieldValueRow fv = fState.values.get(0);
            if (fv.valueKind == ValueKind.COMPOSITE) {
                InstanceRow nxt = fv.childRowId == null ? null : ctx.instancesById.get(fv.childRowId);
                if (nxt == null || nxt.nodeKind != InstanceNodeKind.COMPOSITE || (requireActive && nxt.voided)) {
                    return null;
                }
                curInst = nxt;
            } else if (fv.valueKind == ValueKind.REF) {
                InstanceRow refRow = fv.refRowId == null ? null : ctx.instancesById.get(fv.refRowId);
                if (refRow == null || (requireActive && refRow.voided)) {
                    return null;
                }
                ChasedListItem chased = chaseRefToUltimateRow(ctx, refRow, new HashSet<>(), requireActive);
                if (chased == null
                        || chased.row().nodeKind != InstanceNodeKind.COMPOSITE
                        || (requireActive && chased.row().voided)) {
                    return null;
                }
                curInst = chased.row();
            } else {
                return null;
            }
        }

        String defSeg = pathSegments.get(pathSegments.size() - 1);
        FieldStateRow defState = curInst.fieldsByIdent.get(defSeg);
        if (defState == null || defState.quantity == Quantity.LIST || defState.values.isEmpty()) {
            return null;
        }
        FieldValueRow defVal = defState.values.get(0);
        if (defVal.valueKind != ValueKind.DEF_DATA || defVal.childRowId == null) {
            return null;
        }
        InstanceRow vtdInst = ctx.instancesById.get(defVal.childRowId);
        if (vtdInst == null
                || vtdInst.nodeKind != InstanceNodeKind.COMPOSITE
                || (requireActive && vtdInst.voided)) {
            return null;
        }
        CompositeTypeInfo vtdTypeInfo = ctx.typeInfoByVersionId.get(vtdInst.typeVersionId);
        if (vtdTypeInfo == null || !"def/core/value_type_def".equals(vtdTypeInfo.typeName())) {
            return null;
        }
        String baseVal = extractSingleLiteralValue(vtdInst, "base");
        return baseVal != null && SIX_VALUE_BUILTINS.contains(baseVal) ? baseVal : null;
    }

    private static boolean validateReferenceTarget(
            ExecutionRuntimeContext ctx,
            JdbcTypeCatalog catalog,
            InstanceRow hostInst,
            CompositeTypeInfo hostTypeInfo,
            FieldDef fieldDef,
            String refTargetId,
            boolean requireActive
    ) {
        InstanceRow targetRow = ctx.findAnyByIdent(refTargetId);
        if (targetRow == null) {
            return false;
        }
        if (targetRow.rowId == hostInst.rowId) {
            return false;
        }
        if (requireActive && targetRow.voided) {
            return false;
        }
        if (targetRow.parentRowId == null || targetRow.itemSeq == null) {
            return false;
        }

        InstanceRow tParent = ctx.instancesById.get(targetRow.parentRowId);
        if (tParent == null || tParent.nodeKind != InstanceNodeKind.COMPOSITE) {
            return false;
        }
        FieldStateRow tpField = tParent.fieldsByIdent.get(targetRow.parentFieldIdent);
        if (tpField == null || tpField.quantity != Quantity.LIST) {
            return false;
        }
        boolean landedInParent = false;
        for (FieldValueRow fv : tpField.values) {
            if (Objects.equals(fv.listItemRowId, targetRow.rowId)) {
                landedInParent = true;
                break;
            }
        }
        if (!landedInParent) {
            return false;
        }

        ChasedListItem chased = chaseRefToUltimateRow(ctx, targetRow, new HashSet<>(), requireActive);
        if (chased == null || (requireActive && chased.row().voided)) {
            return false;
        }

        RefTarget rt = fieldDef.refTarget();
        if (rt == null) {
            return false;
        }
        if (!rt.param()) {
            return Objects.equals(targetRow.parentRowId, hostInst.rowId)
                    && rt.identifier().value().equals(targetRow.parentFieldIdent);
        }

        String paramName = rt.identifier().value();
        ParamDef paramDef = null;
        for (ParamDef p : hostTypeInfo.typeDef().params()) {
            if (p.identifier().value().equals(paramName)) {
                paramDef = p;
                break;
            }
        }
        if (paramDef == null || paramDef.quantity() != Quantity.LIST) {
            return false;
        }
        String elemType = resolveUltimateListItemElementType(ctx, catalog, targetRow, requireActive);
        return elemType != null && elemType.equals(paramDef.type().format());
    }

    private static String extractSingleLiteralValue(InstanceRow inst, String fieldIdent) {
        FieldStateRow fs = inst.fieldsByIdent.get(fieldIdent);
        if (fs == null || fs.quantity == Quantity.LIST || fs.values.isEmpty()) {
            return null;
        }
        FieldValueRow fv = fs.values.get(0);
        return fv.valueKind == ValueKind.LITERAL ? fv.literalValue : null;
    }

    private static List<String> collectExistingValueTypeDefBaseDependentLiterals(InstanceRow inst) {
        List<String> out = new ArrayList<>();
        for (String depField : List.of("options", "min_value", "max_value")) {
            FieldStateRow fs = inst.fieldsByIdent.get(depField);
            if (fs == null) {
                continue;
            }
            for (FieldValueRow fv : fs.values) {
                if (fv.valueKind == ValueKind.LITERAL && fv.literalValue != null) {
                    out.add(fv.literalValue);
                }
            }
        }
        return out;
    }

    // =========================================================================
    // 11. 数据库预查、加锁、加载与写入底层方法
    // =========================================================================

    private record ResolvedCompositeOnConnection(ExecutionHeader exec, long instanceRowId) {
    }

    private static ResolvedCompositeOnConnection resolveCompositeTargetOnConnection(
            Connection conn,
            long lockedExecutionRowId,
            String instanceIdent
    ) throws SQLException {
        ExecutionHeader exec = findExecutionById(conn, lockedExecutionRowId);
        if (exec == null) {
            throw new InstException(InstErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: id=" + lockedExecutionRowId);
        }
        if (instanceIdent.length() > MAX_IDENT_LENGTH) {
            throw new InstException(InstErrorCode.INSTANCE_NOT_FOUND, "未找到复合实例: " + instanceIdent);
        }
        TargetImmutableHeader header = findCompositeHeader(conn, instanceIdent);
        if (header == null || header.executionRowId() != lockedExecutionRowId) {
            throw new InstException(InstErrorCode.INSTANCE_NOT_FOUND, "未找到复合实例: " + instanceIdent);
        }
        return new ResolvedCompositeOnConnection(exec, header.instanceRowId());
    }

    private TargetImmutableHeader precheckCompositeTargetReadOnly(String instanceIdent) {
        if (instanceIdent.length() > MAX_IDENT_LENGTH) {
            throw new InstException(InstErrorCode.INSTANCE_NOT_FOUND, "未找到复合实例: " + instanceIdent);
        }
        TargetImmutableHeader header = JdbcTransactions.read(
                dataSource,
                conn -> findCompositeHeader(conn, instanceIdent)
        );
        if (header == null) {
            throw new InstException(InstErrorCode.INSTANCE_NOT_FOUND, "未找到复合实例: " + instanceIdent);
        }
        return header;
    }

    private static TargetImmutableHeader findCompositeHeader(Connection conn, String instanceIdent)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, execution_id, node_kind FROM run_instance WHERE ident = ?")) {
            ps.setString(1, instanceIdent);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                InstanceNodeKind nk = InstanceNodeKind.fromCode(rs.getString(3));
                if (nk != InstanceNodeKind.COMPOSITE) {
                    return null;
                }
                return new TargetImmutableHeader(rs.getLong(1), rs.getLong(2));
            }
        }
    }

    private static boolean existsCompositeInstanceReadUnlocked(Connection conn, String ident) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT node_kind FROM run_instance WHERE ident = ?")) {
            ps.setString(1, ident);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return false;
                }
                return InstanceNodeKind.fromCode(rs.getString(1)) == InstanceNodeKind.COMPOSITE;
            }
        }
    }

    private Long precheckExecutionRowIdReadOnly(String executionIdent) {
        return JdbcTransactions.read(dataSource, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM run_execution WHERE ident = ?")) {
                ps.setString(1, executionIdent);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : null;
                }
            }
        });
    }

    private static ExecutionHeader lockExecutionByIdOrNull(Connection conn, long executionRowId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, ident, stage_ident, entry_version_id FROM run_execution WHERE id = ? FOR UPDATE")) {
            ps.setLong(1, executionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new ExecutionHeader(
                        rs.getLong(1),
                        rs.getString(2),
                        rs.getString(3),
                        rs.getLong(4)
                );
            }
        }
    }

    private static ExecutionHeader lockExecutionById(Connection conn, long executionRowId) throws SQLException {
        ExecutionHeader header = lockExecutionByIdOrNull(conn, executionRowId);
        if (header == null) {
            throw new IllegalStateException("预查存在的 run_execution 在加锁时缺失: id=" + executionRowId);
        }
        return header;
    }

    private static ExecutionHeader findExecutionById(Connection conn, long executionRowId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, ident, stage_ident, entry_version_id FROM run_execution WHERE id = ?")) {
            ps.setLong(1, executionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new ExecutionHeader(
                        rs.getLong(1),
                        rs.getString(2),
                        rs.getString(3),
                        rs.getLong(4)
                );
            }
        }
    }

    private static boolean existsActiveRoot(Connection conn, long executionRowId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM run_instance WHERE execution_id = ? AND parent_instance_id IS NULL AND voided = 0 LIMIT 1")) {
            ps.setLong(1, executionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static boolean existsAnyRoot(Connection conn, long executionRowId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM run_instance WHERE execution_id = ? AND parent_instance_id IS NULL LIMIT 1")) {
            ps.setLong(1, executionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static boolean existsInstanceIdent(Connection conn, String ident) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM run_instance WHERE ident = ? LIMIT 1")) {
            ps.setString(1, ident);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static boolean existsActiveChildSlot(
            Connection conn,
            long parentRowId,
            String fieldIdent,
            Integer itemSeq
    ) throws SQLException {
        if (itemSeq == null) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT 1 FROM run_instance WHERE parent_instance_id = ? AND parent_field_ident = ? AND voided = 0 LIMIT 1")) {
                ps.setLong(1, parentRowId);
                ps.setString(2, fieldIdent);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM run_instance WHERE parent_instance_id = ? AND parent_field_ident = ? AND item_seq = ? AND voided = 0 LIMIT 1")) {
            ps.setLong(1, parentRowId);
            ps.setString(2, fieldIdent);
            ps.setInt(3, itemSeq);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static int queryMaxInstanceMaterialSeqLockingByPk(Connection conn, long instanceRowId) throws SQLException {
        long rowId;
        int seq;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, seq FROM run_instance_material WHERE instance_id = ? ORDER BY seq DESC LIMIT 1")) {
            ps.setLong(1, instanceRowId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return 0;
                }
                rowId = rs.getLong(1);
                seq = rs.getInt(2);
            }
        }
        lockRowByPkForUpdate(conn, "run_instance_material", rowId);
        return seq;
    }

    private static void lockRowByPkForUpdate(Connection conn, String tableName, long rowId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM " + tableName + " WHERE id = ? FOR UPDATE")) {
            ps.setLong(1, rowId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
            }
        }
    }

    private static String allocateOneInstanceIdent(Connection conn) throws SQLException {
        try {
            return RunIdentAllocator.allocateOneInTransaction(conn, IdentUsage.INSTANCE);
        } catch (LinkException ex) {
            if (ex.code() == LinkErrorCode.STORAGE_CONFLICT) {
                throw new InstException(InstErrorCode.STORAGE_CONFLICT, ex.getMessage(), ex);
            }
            throw ex;
        }
    }

    private static List<String> allocateUnboundedInstanceIdents(Connection conn, int count) throws SQLException {
        try {
            return RunIdentAllocator.allocateUnboundedInTransaction(conn, count, IdentUsage.INSTANCE);
        } catch (LinkException ex) {
            if (ex.code() == LinkErrorCode.STORAGE_CONFLICT) {
                throw new InstException(InstErrorCode.STORAGE_CONFLICT, ex.getMessage(), ex);
            }
            throw ex;
        }
    }

    private static Map<Integer, MaterialDocMeta> loadMaterialDocsOfExecution(Connection conn, long executionRowId)
            throws SQLException {
        Map<Integer, MaterialDocMeta> byDocNo = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, doc_no, char_count FROM run_material_doc WHERE execution_id = ?")) {
            ps.setLong(1, executionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    MaterialDocMeta meta = new MaterialDocMeta(rs.getLong(1), rs.getInt(2), rs.getInt(3));
                    byDocNo.put(meta.docNo(), meta);
                }
            }
        }
        return byDocNo;
    }

    private static List<ResolvedMaterialSlice> resolveMaterialsInExecution(
            List<MaterialPosition> positions,
            Map<Integer, MaterialDocMeta> docByNo
    ) {
        List<ResolvedMaterialSlice> out = new ArrayList<>(positions.size());
        for (MaterialPosition mp : positions) {
            out.add(resolveSingleMaterialInExecution(mp, docByNo));
        }
        return out;
    }

    private static ResolvedMaterialSlice resolveSingleMaterialInExecution(
            MaterialPosition mp,
            Map<Integer, MaterialDocMeta> docByNo
    ) {
        MaterialDocMeta doc = docByNo.get(mp.doc());
        if (doc == null) {
            throw new InstException(
                    InstErrorCode.MATERIAL_DOC_NOT_FOUND,
                    "本执行中未找到素材文档: src/d" + mp.doc()
            );
        }
        if (mp.hasRange() && mp.end() > doc.charCount()) {
            throw new InstException(
                    InstErrorCode.MATERIAL_RANGE_OUT_OF_BOUNDS,
                    "素材位置范围超出文档字符长度: " + mp.format() + " (charCount=" + doc.charCount() + ")"
            );
        }
        return new ResolvedMaterialSlice(doc.rowId(), mp.start(), mp.end());
    }

    private static TargetVersionLookup findTypeVersionInCatalog(Connection conn, TypeRef parsedType)
            throws SQLException {
        if (parsedType instanceof StaticTypeRef sr) {
            String sql = """
                    SELECT v.id, v.category
                    FROM type_version v
                    JOIN type_def d ON d.id = v.type_id
                    WHERE d.full_name = ? AND v.status = 'FINAL' AND v.version_no = ?
                    """;
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, sr.name());
                ps.setInt(2, sr.version());
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return null;
                    }
                    return new TargetVersionLookup(rs.getLong(1), rs.getString(2));
                }
            }
        }
        BuiltinTypeRef br = (BuiltinTypeRef) parsedType;
        String sql = """
                SELECT v.id, v.category
                FROM type_version v
                JOIN type_def d ON d.id = v.type_id
                WHERE d.full_name = ? AND v.status = 'BUILTIN'
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, br.name());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new TargetVersionLookup(rs.getLong(1), rs.getString(2));
            }
        }
    }

    private static CompositeTypeInfo loadCompositeTypeInfo(
            Connection conn,
            JdbcTypeCatalog catalog,
            long versionRowId
    ) throws SQLException {
        String sql = """
                SELECT d.full_name, v.status, v.version_no, v.category
                FROM type_version v
                JOIN type_def d ON d.id = v.type_id
                WHERE v.id = ?
                """;
        String fullName;
        String status;
        Integer versionNo;
        String category;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, versionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("未找到 type_version.id=" + versionRowId);
                }
                fullName = rs.getString(1);
                status = rs.getString(2);
                int vNo = rs.getInt(3);
                versionNo = rs.wasNull() ? null : vNo;
                category = rs.getString(4);
            }
        }
        if (!"COMPOSITE".equals(category)) {
            throw new IllegalStateException("实例关联的 type_version 不是复合类型: " + fullName);
        }
        if ("FINAL".equals(status)) {
            FinalizedEntrySpec spec = catalog.readFinalizedEntrySpec(versionRowId);
            CatalogEntry.FinalizedEntry fin = spec.entry();
            return new CompositeTypeInfo(fullName + "@" + versionNo, fin.definition(), fin);
        }
        if ("BUILTIN".equals(status)) {
            Optional<CatalogEntry.BuiltinEntry> builtinOpt = catalog.findBuiltin(new BuiltinTypeRef(fullName));
            if (builtinOpt.isEmpty() || !(builtinOpt.get() instanceof CatalogEntry.BuiltinComposite bc)) {
                throw new IllegalStateException("未找到内置复合类型定义: " + fullName);
            }
            return new CompositeTypeInfo(fullName, bc.definition(), null);
        }
        throw new IllegalStateException("实例关联了非 FINAL/BUILTIN 的 type_version 状态: " + status);
    }

    private static FieldDef findDeclaredField(CompositeTypeDef typeDef, String fieldIdent) {
        for (FieldDef f : typeDef.fields()) {
            if (f.identifier().value().equals(fieldIdent)) {
                return f;
            }
        }
        return null;
    }

    private static int findDeclaredFieldIndex(CompositeTypeDef typeDef, String fieldIdent) {
        List<FieldDef> fields = typeDef.fields();
        for (int i = 0; i < fields.size(); i++) {
            if (fields.get(i).identifier().value().equals(fieldIdent)) {
                return i;
            }
        }
        return -1;
    }

    private static long insertCompositeInstanceRow(
            Connection conn,
            String ident,
            long executionRowId,
            Long parentRowId,
            String parentFieldIdent,
            Integer itemSeq,
            long typeVersionRowId
    ) throws SQLException {
        String sql = """
                INSERT INTO run_instance (
                    ident, execution_id, parent_instance_id, parent_field_ident, item_seq,
                    node_kind, type_kind, type_version_id, dynamic_type_id,
                    status, voided, active_marker
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, 0, 1)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, ident);
            ps.setLong(2, executionRowId);
            if (parentRowId != null) {
                ps.setLong(3, parentRowId);
                ps.setString(4, parentFieldIdent);
            } else {
                ps.setNull(3, Types.BIGINT);
                ps.setNull(4, Types.VARCHAR);
            }
            if (itemSeq != null) {
                ps.setInt(5, itemSeq);
            } else {
                ps.setNull(5, Types.INTEGER);
            }
            ps.setString(6, InstanceNodeKind.COMPOSITE.code());
            ps.setString(7, InstanceTypeKind.STATIC_OR_BUILTIN.code());
            ps.setLong(8, typeVersionRowId);
            ps.setString(9, InstanceStatus.PROCESSING.code());
            executeUpdateTranslatingStorageConflict(ps);
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new IllegalStateException("插入 run_instance (COMPOSITE) 未返回主键: " + ident);
                }
                return keys.getLong(1);
            }
        }
    }

    private static long insertListItemLeafRow(
            Connection conn,
            String ident,
            long executionRowId,
            long parentRowId,
            String parentFieldIdent,
            int itemSeq
    ) throws SQLException {
        String sql = """
                INSERT INTO run_instance (
                    ident, execution_id, parent_instance_id, parent_field_ident, item_seq,
                    node_kind, type_kind, type_version_id, dynamic_type_id,
                    status, voided, active_marker
                ) VALUES (?, ?, ?, ?, ?, ?, NULL, NULL, NULL, ?, 0, 1)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, ident);
            ps.setLong(2, executionRowId);
            ps.setLong(3, parentRowId);
            ps.setString(4, parentFieldIdent);
            ps.setInt(5, itemSeq);
            ps.setString(6, InstanceNodeKind.LIST_ITEM_LEAF.code());
            ps.setString(7, InstanceStatus.PROCESSING.code());
            executeUpdateTranslatingStorageConflict(ps);
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new IllegalStateException("插入 run_instance (LIST_ITEM_LEAF) 未返回主键: " + ident);
                }
                return keys.getLong(1);
            }
        }
    }

    private static void insertInstanceMaterials(
            Connection conn,
            long instanceRowId,
            List<ResolvedMaterialSlice> materials,
            InstanceMaterialSource source
    ) throws SQLException {
        for (int i = 0; i < materials.size(); i++) {
            insertSingleInstanceMaterial(conn, instanceRowId, i + 1, materials.get(i), source);
        }
    }

    private static void insertSingleInstanceMaterial(
            Connection conn,
            long instanceRowId,
            int seq,
            ResolvedMaterialSlice slice,
            InstanceMaterialSource source
    ) throws SQLException {
        String sql = """
                INSERT INTO run_instance_material (
                    instance_id, seq, material_doc_id, start_pos, end_pos, source_kind
                ) VALUES (?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, instanceRowId);
            ps.setInt(2, seq);
            ps.setLong(3, slice.docRowId());
            if (slice.start() != null) {
                ps.setInt(4, slice.start());
                ps.setInt(5, slice.end());
            } else {
                ps.setNull(4, Types.INTEGER);
                ps.setNull(5, Types.INTEGER);
            }
            ps.setString(6, source.code());
            ps.executeUpdate();
        }
    }

    private static void insertInitialFieldStates(
            Connection conn,
            long instanceRowId,
            CompositeTypeDef typeDef
    ) throws SQLException {
        String sql = """
                INSERT INTO run_field_state (
                    instance_id, field_seq, field_ident, status,
                    blocked_by_problem_id, missing_provided_by, missing_provide_when
                ) VALUES (?, ?, ?, ?, NULL, NULL, NULL)
                """;
        List<FieldDef> fields = typeDef.fields();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < fields.size(); i++) {
                ps.setLong(1, instanceRowId);
                ps.setInt(2, i + 1);
                ps.setString(3, fields.get(i).identifier().value());
                ps.setString(4, FieldStatus.PENDING.code());
                executeUpdateTranslatingStorageConflict(ps);
            }
        }
    }

    private static void deleteFieldValuesAndSources(Connection conn, FieldStateRow curField) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM run_value_source WHERE id = ?")) {
            for (FieldValueRow fv : curField.values) {
                for (Long srcRowId : fv.sourceRowIds) {
                    ps.setLong(1, srcRowId);
                    ps.executeUpdate();
                }
            }
        }
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM run_field_value WHERE id = ?")) {
            for (FieldValueRow fv : curField.values) {
                ps.setLong(1, fv.rowId);
                ps.executeUpdate();
            }
        }
    }

    private static void updateFieldStateRow(
            Connection conn,
            long fieldStateRowId,
            FieldStatus status,
            String providedBy,
            String provideWhen
    ) throws SQLException {
        String sql = """
                UPDATE run_field_state
                SET status = ?,
                    blocked_by_problem_id = NULL,
                    missing_provided_by = ?,
                    missing_provide_when = ?,
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, status.code());
            if (providedBy != null) {
                ps.setString(2, providedBy);
                ps.setString(3, provideWhen);
            } else {
                ps.setNull(2, Types.VARCHAR);
                ps.setNull(3, Types.VARCHAR);
            }
            ps.setLong(4, fieldStateRowId);
            executeUpdateTranslatingStorageConflict(ps);
        }
    }

    private static long insertFieldValueRow(
            Connection conn,
            long fieldStateRowId,
            int itemSeq,
            Long listItemRowId,
            ValueKind valueKind,
            String literalValue,
            Long childRowId,
            Long refRowId,
            ValueSourceKind sourceKind,
            FieldStatus itemStatus,
            String providedBy,
            String provideWhen
    ) throws SQLException {
        String sql = """
                INSERT INTO run_field_value (
                    field_state_id, item_seq, list_item_instance_id, value_kind,
                    literal_value, child_instance_id, ref_instance_id,
                    source_kind, item_status, blocked_by_problem_id,
                    missing_provided_by, missing_provide_when
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, fieldStateRowId);
            ps.setInt(2, itemSeq);
            if (listItemRowId != null) {
                ps.setLong(3, listItemRowId);
            } else {
                ps.setNull(3, Types.BIGINT);
            }
            ps.setString(4, valueKind.code());
            if (literalValue != null) {
                ps.setString(5, literalValue);
            } else {
                ps.setNull(5, Types.VARCHAR);
            }
            if (childRowId != null) {
                ps.setLong(6, childRowId);
            } else {
                ps.setNull(6, Types.BIGINT);
            }
            if (refRowId != null) {
                ps.setLong(7, refRowId);
            } else {
                ps.setNull(7, Types.BIGINT);
            }
            ps.setString(8, sourceKind.code());
            ps.setString(9, itemStatus.code());
            if (providedBy != null) {
                ps.setString(10, providedBy);
                ps.setString(11, provideWhen);
            } else {
                ps.setNull(10, Types.VARCHAR);
                ps.setNull(11, Types.VARCHAR);
            }
            executeUpdateTranslatingStorageConflict(ps);
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new IllegalStateException("插入 run_field_value 未返回主键");
                }
                return keys.getLong(1);
            }
        }
    }

    private static void insertValueSourceRows(
            Connection conn,
            long fieldValueRowId,
            List<BasisRef> basisRefs,
            List<ResolvedMaterialSlice> matSlices
    ) throws SQLException {
        String sql = """
                INSERT INTO run_value_source (
                    field_value_id, seq, entry_kind,
                    material_doc_id, start_pos, end_pos,
                    basis_instance_id, basis_field_ident
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """;
        int seq = 0;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (BasisRef bRef : basisRefs) {
                seq++;
                ps.setLong(1, fieldValueRowId);
                ps.setInt(2, seq);
                ps.setString(3, "BASIS_POSITION");
                ps.setNull(4, Types.BIGINT);
                ps.setNull(5, Types.INTEGER);
                ps.setNull(6, Types.INTEGER);
                ps.setLong(7, bRef.instanceRowId());
                if (bRef.fieldIdent() != null) {
                    ps.setString(8, bRef.fieldIdent());
                } else {
                    ps.setNull(8, Types.VARCHAR);
                }
                executeUpdateTranslatingStorageConflict(ps);
            }
            for (ResolvedMaterialSlice mat : matSlices) {
                seq++;
                ps.setLong(1, fieldValueRowId);
                ps.setInt(2, seq);
                ps.setString(3, "MATERIAL");
                ps.setLong(4, mat.docRowId());
                if (mat.start() != null) {
                    ps.setInt(5, mat.start());
                    ps.setInt(6, mat.end());
                } else {
                    ps.setNull(5, Types.INTEGER);
                    ps.setNull(6, Types.INTEGER);
                }
                ps.setNull(7, Types.BIGINT);
                ps.setNull(8, Types.VARCHAR);
                executeUpdateTranslatingStorageConflict(ps);
            }
        }
    }

    private static void executeUpdateTranslatingStorageConflict(PreparedStatement ps) throws SQLException {
        try {
            ps.executeUpdate();
        } catch (SQLException ex) {
            if (DbConstraintClassifier.isValueTooLong(ex)
                    || DbConstraintClassifier.extractConstraintName(ex)
                            .filter("uk_run_instance_active_list_item"::equals)
                            .isPresent()) {
                throw new InstException(InstErrorCode.STORAGE_CONFLICT, "数据库写入违反列宽或唯一槽位约束", ex);
            }
            throw ex;
        }
    }

    private static InstanceRow loadSingleInstanceForUpdate(Connection conn, long rowId) throws SQLException {
        String sql = """
                SELECT id, ident, execution_id, parent_instance_id, parent_field_ident, item_seq,
                       node_kind, type_kind, type_version_id, status, voided, void_reason, voided_by_instance_id
                FROM run_instance
                WHERE id = ?
                FOR UPDATE
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, rowId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return mapInstanceRow(rs);
            }
        }
    }

    private static List<InstanceRow> loadInstancesOfExecution(
            Connection conn,
            long executionRowId
    ) throws SQLException {
        String sql = """
                SELECT id, ident, execution_id, parent_instance_id, parent_field_ident, item_seq,
                       node_kind, type_kind, type_version_id, status, voided, void_reason, voided_by_instance_id
                FROM run_instance
                WHERE execution_id = ?
                ORDER BY id ASC
                """;
        List<InstanceRow> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, executionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapInstanceRow(rs));
                }
            }
        }
        return list;
    }

    private static InstanceRow mapInstanceRow(ResultSet rs) throws SQLException {
        long rowId = rs.getLong("id");
        String ident = rs.getString("ident");
        long execRowId = rs.getLong("execution_id");
        long pId = rs.getLong("parent_instance_id");
        Long parentRowId = rs.wasNull() ? null : pId;
        String parentField = rs.getString("parent_field_ident");
        int iSeq = rs.getInt("item_seq");
        Integer itemSeq = rs.wasNull() ? null : iSeq;
        InstanceNodeKind nodeKind = InstanceNodeKind.fromCode(rs.getString("node_kind"));
        String tkRaw = rs.getString("type_kind");
        InstanceTypeKind typeKind = tkRaw == null ? null : InstanceTypeKind.fromCode(tkRaw);
        long tvId = rs.getLong("type_version_id");
        Long typeVersionId = rs.wasNull() ? null : tvId;
        InstanceStatus status = InstanceStatus.fromCode(rs.getString("status"));
        boolean voided = rs.getInt("voided") != 0;
        String voidReason = rs.getString("void_reason");
        long vbyId = rs.getLong("voided_by_instance_id");
        Long voidedByRowId = rs.wasNull() ? null : vbyId;
        return new InstanceRow(
                rowId,
                ident,
                execRowId,
                parentRowId,
                parentField,
                itemSeq,
                nodeKind,
                typeKind,
                typeVersionId,
                status,
                voided,
                voidReason,
                voidedByRowId
        );
    }

    private static ExecutionRuntimeContext loadExecutionRuntimeContext(
            Connection conn,
            JdbcTypeCatalog catalog,
            ExecutionHeader exec
    ) throws SQLException {
        List<InstanceRow> instances = loadInstancesOfExecution(conn, exec.rowId());
        Map<Long, InstanceRow> instancesById = new LinkedHashMap<>(instances.size());
        Map<String, InstanceRow> instancesByIdent = new HashMap<>(instances.size());
        List<Long> compositeRowIds = new ArrayList<>();
        Set<Long> versionIds = new LinkedHashSet<>();

        for (InstanceRow row : instances) {
            instancesById.put(row.rowId, row);
            instancesByIdent.put(row.ident, row);
            if (row.nodeKind == InstanceNodeKind.COMPOSITE) {
                compositeRowIds.add(row.rowId);
                if (row.typeVersionId != null) {
                    versionIds.add(row.typeVersionId);
                }
            }
        }

        Map<Long, CompositeTypeInfo> typeInfoByVersionId = new HashMap<>(versionIds.size());
        for (Long verId : versionIds) {
            typeInfoByVersionId.put(verId, loadCompositeTypeInfo(conn, catalog, verId));
        }

        Map<Integer, MaterialDocMeta> docByNo = new HashMap<>();
        Map<Long, MaterialDocMeta> docById = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, doc_no, char_count FROM run_material_doc WHERE execution_id = ?")) {
            ps.setLong(1, exec.rowId());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    MaterialDocMeta meta = new MaterialDocMeta(rs.getLong(1), rs.getInt(2), rs.getInt(3));
                    docByNo.put(meta.docNo(), meta);
                    docById.put(meta.rowId(), meta);
                }
            }
        }

        if (!compositeRowIds.isEmpty()) {
            // 1. 加载 run_instance_material
            for (List<Long> chunk : chunkIds(compositeRowIds)) {
                String sql = "SELECT instance_id, seq, material_doc_id, start_pos, end_pos, source_kind "
                        + "FROM run_instance_material WHERE instance_id IN (" + placeholders(chunk.size()) + ") "
                        + "ORDER BY instance_id ASC, seq ASC";
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    bindLongList(ps, chunk);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            long instRowId = rs.getLong(1);
                            long docRowId = rs.getLong(3);
                            int sPos = rs.getInt(4);
                            Integer startPos = rs.wasNull() ? null : sPos;
                            int ePos = rs.getInt(5);
                            Integer endPos = rs.wasNull() ? null : ePos;
                            InstanceMaterialSource src = InstanceMaterialSource.fromCode(rs.getString(6));
                            MaterialDocMeta docMeta = docById.get(docRowId);
                            if (docMeta == null) {
                                throw new IllegalStateException("run_instance_material 引用了不存在的文档 id=" + docRowId);
                            }
                            String posStr = formatMaterialPos(docMeta.docNo(), startPos, endPos);
                            instancesById.get(instRowId).materials.add(new InstanceMaterialEntry(posStr, src));
                        }
                    }
                }
            }

            // 2. 加载 run_field_state
            Map<Long, FieldStateRow> fieldStateById = new LinkedHashMap<>();
            Set<Long> referencedProblemRowIds = new LinkedHashSet<>();
            for (List<Long> chunk : chunkIds(compositeRowIds)) {
                String sql = "SELECT id, instance_id, field_seq, field_ident, status, "
                        + "blocked_by_problem_id, missing_provided_by, missing_provide_when "
                        + "FROM run_field_state WHERE instance_id IN (" + placeholders(chunk.size()) + ") "
                        + "ORDER BY instance_id ASC, field_seq ASC";
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    bindLongList(ps, chunk);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            long fsId = rs.getLong(1);
                            long instRowId = rs.getLong(2);
                            int fieldSeq = rs.getInt(3);
                            String fieldIdent = rs.getString(4);
                            FieldStatus status = FieldStatus.fromCode(rs.getString(5));
                            long rawBlockedProbId = rs.getLong(6);
                            Long blockedByProblemRowId = rs.wasNull() ? null : rawBlockedProbId;
                            if (blockedByProblemRowId != null) {
                                referencedProblemRowIds.add(blockedByProblemRowId);
                            }
                            String providedBy = rs.getString(7);
                            String provideWhen = rs.getString(8);

                            InstanceRow owner = instancesById.get(instRowId);
                            CompositeTypeInfo typeInfo = typeInfoByVersionId.get(owner.typeVersionId);
                            FieldDef fDef = findDeclaredField(typeInfo.typeDef(), fieldIdent);
                            if (fDef == null) {
                                throw new IllegalStateException("run_field_state 存在未声明字段: " + fieldIdent);
                            }
                            FieldStateRow fsRow = new FieldStateRow(
                                    fsId,
                                    fieldSeq,
                                    fieldIdent,
                                    fDef.quantity(),
                                    status,
                                    blockedByProblemRowId,
                                    providedBy,
                                    provideWhen
                            );
                            owner.orderedFields.add(fsRow);
                            owner.fieldsByIdent.put(fieldIdent, fsRow);
                            fieldStateById.put(fsId, fsRow);
                        }
                    }
                }
            }

            // 3. 加载 run_field_value
            if (!fieldStateById.isEmpty()) {
                List<Long> fsIds = new ArrayList<>(fieldStateById.keySet());
                Map<Long, FieldValueRow> fieldValueById = new LinkedHashMap<>();
                for (List<Long> chunk : chunkIds(fsIds)) {
                    String sql = "SELECT id, field_state_id, item_seq, list_item_instance_id, value_kind, "
                            + "literal_value, child_instance_id, ref_instance_id, source_kind, item_status, "
                            + "blocked_by_problem_id, missing_provided_by, missing_provide_when "
                            + "FROM run_field_value WHERE field_state_id IN (" + placeholders(chunk.size()) + ") "
                            + "ORDER BY field_state_id ASC, item_seq ASC";
                    try (PreparedStatement ps = conn.prepareStatement(sql)) {
                        bindLongList(ps, chunk);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                long fvId = rs.getLong(1);
                                long fsId = rs.getLong(2);
                                int itemSeq = rs.getInt(3);
                                long liId = rs.getLong(4);
                                Long listItemRowId = rs.wasNull() ? null : liId;
                                ValueKind vk = ValueKind.fromCode(rs.getString(5));
                                String litVal = rs.getString(6);
                                long chId = rs.getLong(7);
                                Long childRowId = rs.wasNull() ? null : chId;
                                long rfId = rs.getLong(8);
                                Long refRowId = rs.wasNull() ? null : rfId;
                                ValueSourceKind srcKind = ValueSourceKind.fromCode(rs.getString(9));
                                FieldStatus itemStatus = FieldStatus.fromCode(rs.getString(10));
                                long rawBlockedProbId = rs.getLong(11);
                                Long blockedByProblemRowId = rs.wasNull() ? null : rawBlockedProbId;
                                if (blockedByProblemRowId != null) {
                                    referencedProblemRowIds.add(blockedByProblemRowId);
                                }
                                String providedBy = rs.getString(12);
                                String provideWhen = rs.getString(13);

                                FieldValueRow fvRow = new FieldValueRow(
                                        fvId,
                                        itemSeq,
                                        listItemRowId,
                                        vk,
                                        litVal,
                                        childRowId,
                                        refRowId,
                                        srcKind,
                                        itemStatus,
                                        blockedByProblemRowId,
                                        providedBy,
                                        provideWhen
                                );
                                fieldStateById.get(fsId).values.add(fvRow);
                                fieldValueById.put(fvId, fvRow);
                            }
                        }
                    }
                }

                // 3b. 仅当存在非空 blocked_by_problem_id 时分块回查 run_problem 并映射为 "p" + problem_no
                if (!referencedProblemRowIds.isEmpty()) {
                    Map<Long, String> problemIdentById = new HashMap<>(referencedProblemRowIds.size());
                    for (List<Long> chunk : chunkIds(new ArrayList<>(referencedProblemRowIds))) {
                        String sql = "SELECT id, execution_id, problem_no FROM run_problem WHERE id IN ("
                                + placeholders(chunk.size()) + ")";
                        try (PreparedStatement ps = conn.prepareStatement(sql)) {
                            bindLongList(ps, chunk);
                            try (ResultSet rs = ps.executeQuery()) {
                                while (rs.next()) {
                                    long probRowId = rs.getLong(1);
                                    long probExecRowId = rs.getLong(2);
                                    int probNo = rs.getInt(3);
                                    if (probExecRowId != exec.rowId()) {
                                        throw new IllegalStateException(
                                                "blocked_by_problem_id 跨执行引用了其他执行的问题: problemId="
                                                        + probRowId + ", expectedExec=" + exec.rowId()
                                                        + ", actualExec=" + probExecRowId
                                        );
                                    }
                                    problemIdentById.put(probRowId, "p" + probNo);
                                }
                            }
                        }
                    }
                    for (Long refProbId : referencedProblemRowIds) {
                        if (!problemIdentById.containsKey(refProbId)) {
                            throw new IllegalStateException(
                                    "blocked_by_problem_id 指向的 run_problem 不存在: id=" + refProbId
                            );
                        }
                    }
                    for (FieldStateRow fsRow : fieldStateById.values()) {
                        if (fsRow.blockedByProblemRowId != null) {
                            fsRow.blockedByProblem = problemIdentById.get(fsRow.blockedByProblemRowId);
                        }
                        for (FieldValueRow fvRow : fsRow.values) {
                            if (fvRow.blockedByProblemRowId != null) {
                                fvRow.blockedByProblem = problemIdentById.get(fvRow.blockedByProblemRowId);
                            }
                        }
                    }
                }

                // 4. 加载 run_value_source
                if (!fieldValueById.isEmpty()) {
                    List<Long> fvIds = new ArrayList<>(fieldValueById.keySet());
                    for (List<Long> chunk : chunkIds(fvIds)) {
                        String sql = "SELECT id, field_value_id, seq, entry_kind, material_doc_id, start_pos, end_pos, "
                                + "basis_instance_id, basis_field_ident "
                                + "FROM run_value_source WHERE field_value_id IN (" + placeholders(chunk.size()) + ") "
                                + "ORDER BY field_value_id ASC, seq ASC";
                        try (PreparedStatement ps = conn.prepareStatement(sql)) {
                            bindLongList(ps, chunk);
                            try (ResultSet rs = ps.executeQuery()) {
                                while (rs.next()) {
                                    long srcRowId = rs.getLong(1);
                                    long fvId = rs.getLong(2);
                                    String entryKind = rs.getString(4);
                                    FieldValueRow fvRow = fieldValueById.get(fvId);
                                    fvRow.sourceRowIds.add(srcRowId);
                                    if ("MATERIAL".equals(entryKind)) {
                                        long docRowId = rs.getLong(5);
                                        int sPos = rs.getInt(6);
                                        Integer startPos = rs.wasNull() ? null : sPos;
                                        int ePos = rs.getInt(7);
                                        Integer endPos = rs.wasNull() ? null : ePos;
                                        MaterialDocMeta docMeta = docById.get(docRowId);
                                        if (docMeta == null) {
                                            throw new IllegalStateException("run_value_source 引用了不存在的文档 id=" + docRowId);
                                        }
                                        fvRow.materialPositions.add(formatMaterialPos(docMeta.docNo(), startPos, endPos));
                                    } else if ("BASIS_POSITION".equals(entryKind)) {
                                        long basisInstId = rs.getLong(8);
                                        String basisField = rs.getString(9);
                                        fvRow.basisRefs.add(new BasisRef(basisInstId, basisField));
                                    } else {
                                        throw new IllegalStateException("未知的 run_value_source.entry_kind: " + entryKind);
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        return new ExecutionRuntimeContext(
                exec,
                instances,
                instancesById,
                instancesByIdent,
                typeInfoByVersionId,
                docByNo
        );
    }

    private static InstanceSnapshot buildCompositeSnapshot(ExecutionRuntimeContext ctx, InstanceRow row) {
        if (row == null || row.nodeKind != InstanceNodeKind.COMPOSITE) {
            throw new IllegalStateException("目标行不是 COMPOSITE 实例");
        }
        CompositeTypeInfo typeInfo = ctx.typeInfoByVersionId.get(row.typeVersionId);
        String position = deriveInstancePosition(row, ctx.instancesById, ctx.exec.stageIdent());
        String parentIdent = row.parentRowId == null ? null : ctx.instancesById.get(row.parentRowId).ident;
        String voidedByIdent = null;
        if (row.voided && row.voidedByRowId != null) {
            InstanceRow vbyRow = ctx.instancesById.get(row.voidedByRowId);
            if (vbyRow == null) {
                throw new IllegalStateException("未找到 voided_by_instance_id=" + row.voidedByRowId);
            }
            voidedByIdent = vbyRow.ident;
        }

        List<FieldStateSnapshot> fieldSnaps = new ArrayList<>(row.orderedFields.size());
        for (FieldStateRow fs : row.orderedFields) {
            if (fs.quantity == Quantity.LIST) {
                List<ExtractionResultSnapshot> items = new ArrayList<>(fs.values.size());
                for (FieldValueRow fv : fs.values) {
                    items.add(buildExtractionSnapshot(ctx, fv, true));
                }
                fieldSnaps.add(new FieldStateSnapshot(
                        fs.fieldIdent,
                        fs.quantity,
                        fs.status,
                        fs.blockedByProblem,
                        fs.providedBy,
                        fs.provideWhen,
                        null,
                        items
                ));
            } else {
                ExtractionResultSnapshot single = fs.values.isEmpty()
                        ? null
                        : buildExtractionSnapshot(ctx, fs.values.get(0), false);
                fieldSnaps.add(new FieldStateSnapshot(
                        fs.fieldIdent,
                        fs.quantity,
                        fs.status,
                        fs.blockedByProblem,
                        fs.providedBy,
                        fs.provideWhen,
                        single,
                        null
                ));
            }
        }

        return new InstanceSnapshot(
                row.ident,
                ctx.exec.ident(),
                position,
                row.nodeKind,
                row.typeKind,
                typeInfo.typeName(),
                parentIdent,
                row.parentFieldIdent,
                row.itemSeq,
                row.status,
                row.voided,
                row.voided ? row.voidReason : null,
                voidedByIdent,
                row.materials,
                fieldSnaps
        );
    }

    private static ExtractionResultSnapshot buildExtractionSnapshot(
            ExecutionRuntimeContext ctx,
            FieldValueRow fv,
            boolean isList
    ) {
        Integer itemSeq = null;
        String itemId = null;
        String itemPosition = null;
        if (isList) {
            InstanceRow itemRow = ctx.instancesById.get(fv.listItemRowId);
            if (itemRow == null) {
                throw new IllegalStateException("未找到 list_item_instance_id=" + fv.listItemRowId);
            }
            itemSeq = fv.itemSeq;
            itemId = itemRow.ident;
            itemPosition = deriveInstancePosition(itemRow, ctx.instancesById, ctx.exec.stageIdent());
        }

        String childIdent = null;
        String refPosition = null;
        String refTargetIdent = null;
        if (fv.valueKind == ValueKind.COMPOSITE || fv.valueKind == ValueKind.DEF_DATA) {
            InstanceRow childRow = ctx.instancesById.get(fv.childRowId);
            if (childRow == null) {
                throw new IllegalStateException("未找到 child_instance_id=" + fv.childRowId);
            }
            childIdent = childRow.ident;
        } else if (fv.valueKind == ValueKind.REF) {
            InstanceRow refRow = ctx.instancesById.get(fv.refRowId);
            if (refRow == null) {
                throw new IllegalStateException("未找到 ref_instance_id=" + fv.refRowId);
            }
            refTargetIdent = refRow.ident;
            refPosition = deriveInstancePosition(refRow, ctx.instancesById, ctx.exec.stageIdent());
        }

        List<String> basisPositions = null;
        if (fv.sourceKind == ValueSourceKind.INFERENCE) {
            basisPositions = new ArrayList<>(fv.basisRefs.size());
            for (BasisRef bRef : fv.basisRefs) {
                InstanceRow bRow = ctx.instancesById.get(bRef.instanceRowId());
                if (bRow == null) {
                    throw new IllegalStateException("未找到 basis_instance_id=" + bRef.instanceRowId());
                }
                String bPos = deriveInstancePosition(bRow, ctx.instancesById, ctx.exec.stageIdent());
                if (bRef.fieldIdent() != null) {
                    bPos = bPos + "/" + bRef.fieldIdent();
                }
                basisPositions.add(bPos);
            }
        }
        ValueSourceSnapshot srcSnap = new ValueSourceSnapshot(fv.sourceKind, basisPositions, fv.materialPositions);

        return new ExtractionResultSnapshot(
                itemSeq,
                itemId,
                itemPosition,
                fv.valueKind,
                fv.valueKind == ValueKind.LITERAL ? fv.literalValue : null,
                childIdent,
                refPosition,
                refTargetIdent,
                srcSnap,
                fv.itemStatus,
                fv.blockedByProblem,
                fv.providedBy,
                fv.provideWhen
        );
    }

    private static String formatMaterialPos(int docNo, Integer startPos, Integer endPos) {
        return startPos == null ? "src/d" + docNo : "src/d" + docNo + "/" + startPos + "~" + endPos;
    }

    private static List<List<Long>> chunkIds(List<Long> ids) {
        if (ids.size() <= IN_CLAUSE_CHUNK_SIZE) {
            return List.of(ids);
        }
        List<List<Long>> chunks = new ArrayList<>();
        for (int i = 0; i < ids.size(); i += IN_CLAUSE_CHUNK_SIZE) {
            chunks.add(ids.subList(i, Math.min(ids.size(), i + IN_CLAUSE_CHUNK_SIZE)));
        }
        return chunks;
    }

    private static String placeholders(int count) {
        return String.join(", ", Collections.nCopies(count, "?"));
    }

    private static void bindLongList(PreparedStatement ps, List<Long> ids) throws SQLException {
        for (int i = 0; i < ids.size(); i++) {
            ps.setLong(i + 1, ids.get(i));
        }
    }

    // =========================================================================
    // 12. 内部查询与运行态数据承载结构
    // =========================================================================

    private record TargetImmutableHeader(long instanceRowId, long executionRowId) {
    }

    private record ExecutionHeader(long rowId, String ident, String stageIdent, long entryVersionId) {
    }

    private record MaterialDocMeta(long rowId, int docNo, int charCount) {
    }

    private record ResolvedMaterialSlice(long docRowId, Integer start, Integer end) {
    }

    private record TargetVersionLookup(long versionRowId, String category) {
    }

    private record CompositeTypeInfo(
            String typeName,
            CompositeTypeDef typeDef,
            CatalogEntry.FinalizedEntry finalizedEntry
    ) {
    }

    private record BasisRef(long instanceRowId, String fieldIdent) {
    }

    private record ChasedListItem(InstanceRow row, FieldValueRow landedValue) {
    }

    private static final class InstanceRow {
        private final long rowId;
        private final String ident;
        private final long executionRowId;
        private final Long parentRowId;
        private final String parentFieldIdent;
        private final Integer itemSeq;
        private final InstanceNodeKind nodeKind;
        private final InstanceTypeKind typeKind;
        private final Long typeVersionId;
        private final InstanceStatus status;
        private final boolean voided;
        private final String voidReason;
        private final Long voidedByRowId;
        private final List<InstanceMaterialEntry> materials = new ArrayList<>();
        private final List<FieldStateRow> orderedFields = new ArrayList<>();
        private final Map<String, FieldStateRow> fieldsByIdent = new LinkedHashMap<>();

        private InstanceRow(
                long rowId,
                String ident,
                long executionRowId,
                Long parentRowId,
                String parentFieldIdent,
                Integer itemSeq,
                InstanceNodeKind nodeKind,
                InstanceTypeKind typeKind,
                Long typeVersionId,
                InstanceStatus status,
                boolean voided,
                String voidReason,
                Long voidedByRowId
        ) {
            this.rowId = rowId;
            this.ident = ident;
            this.executionRowId = executionRowId;
            this.parentRowId = parentRowId;
            this.parentFieldIdent = parentFieldIdent;
            this.itemSeq = itemSeq;
            this.nodeKind = nodeKind;
            this.typeKind = typeKind;
            this.typeVersionId = typeVersionId;
            this.status = status;
            this.voided = voided;
            this.voidReason = voidReason;
            this.voidedByRowId = voidedByRowId;
        }
    }

    private static final class FieldStateRow {
        private final long rowId;
        private final int fieldSeq;
        private final String fieldIdent;
        private final Quantity quantity;
        private final FieldStatus status;
        private final Long blockedByProblemRowId;
        private String blockedByProblem;
        private final String providedBy;
        private final String provideWhen;
        private final List<FieldValueRow> values = new ArrayList<>();

        private FieldStateRow(
                long rowId,
                int fieldSeq,
                String fieldIdent,
                Quantity quantity,
                FieldStatus status,
                Long blockedByProblemRowId,
                String providedBy,
                String provideWhen
        ) {
            this.rowId = rowId;
            this.fieldSeq = fieldSeq;
            this.fieldIdent = fieldIdent;
            this.quantity = quantity;
            this.status = status;
            this.blockedByProblemRowId = blockedByProblemRowId;
            this.providedBy = providedBy;
            this.provideWhen = provideWhen;
        }
    }

    private static final class FieldValueRow {
        private final long rowId;
        private final int itemSeq;
        private final Long listItemRowId;
        private final ValueKind valueKind;
        private final String literalValue;
        private final Long childRowId;
        private final Long refRowId;
        private final ValueSourceKind sourceKind;
        private final FieldStatus itemStatus;
        private final Long blockedByProblemRowId;
        private String blockedByProblem;
        private final String providedBy;
        private final String provideWhen;
        private final List<Long> sourceRowIds = new ArrayList<>();
        private final List<BasisRef> basisRefs = new ArrayList<>();
        private final List<String> materialPositions = new ArrayList<>();

        private FieldValueRow(
                long rowId,
                int itemSeq,
                Long listItemRowId,
                ValueKind valueKind,
                String literalValue,
                Long childRowId,
                Long refRowId,
                ValueSourceKind sourceKind,
                FieldStatus itemStatus,
                Long blockedByProblemRowId,
                String providedBy,
                String provideWhen
        ) {
            this.rowId = rowId;
            this.itemSeq = itemSeq;
            this.listItemRowId = listItemRowId;
            this.valueKind = valueKind;
            this.literalValue = literalValue;
            this.childRowId = childRowId;
            this.refRowId = refRowId;
            this.sourceKind = sourceKind;
            this.itemStatus = itemStatus;
            this.blockedByProblemRowId = blockedByProblemRowId;
            this.providedBy = providedBy;
            this.provideWhen = provideWhen;
        }
    }

    private record ExecutionRuntimeContext(
            ExecutionHeader exec,
            List<InstanceRow> orderedInstances,
            Map<Long, InstanceRow> instancesById,
            Map<String, InstanceRow> instancesByIdent,
            Map<Long, CompositeTypeInfo> typeInfoByVersionId,
            Map<Integer, MaterialDocMeta> docByNo
    ) {
        private InstanceRow findAnyByIdent(String ident) {
            if (ident == null || ident.length() > MAX_IDENT_LENGTH) {
                return null;
            }
            return instancesByIdent.get(ident);
        }

        private InstanceRow findCompositeByIdent(String ident) {
            InstanceRow row = findAnyByIdent(ident);
            return row != null && row.nodeKind == InstanceNodeKind.COMPOSITE ? row : null;
        }
    }
}
