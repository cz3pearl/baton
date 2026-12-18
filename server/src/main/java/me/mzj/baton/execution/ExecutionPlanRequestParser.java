package me.mzj.baton.execution;

import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.link.ExecutionStatus;
import me.mzj.baton.lang.link.LinkErrorCode;
import me.mzj.baton.lang.link.LinkException;
import me.mzj.baton.lang.link.LinkRuntimeService;
import me.mzj.baton.lang.model.ModelFormatException;
import me.mzj.baton.lang.model.TypePackageReader;
import me.mzj.baton.lang.model.TypePackageReader.RawArray;
import me.mzj.baton.lang.model.TypePackageReader.RawJsonValue;
import me.mzj.baton.lang.model.TypePackageReader.RawNull;
import me.mzj.baton.lang.model.TypePackageReader.RawObject;
import me.mzj.baton.lang.model.TypePackageReader.RawString;
import me.mzj.baton.typelibrary.TypeLibraryRequestParser;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 链接与执行计划接口请求体严格解析器（计划 3.4，对齐 {@code docs/design/execution-plan-api.md} 第一、三、四节）：
 * <ul>
 *   <li>同源复用 {@link TypeLibraryRequestParser#decodeStrictUtf8(byte[])} 与
 *       {@link TypePackageReader#parseStrictJson(String)}，拒绝空体、BOM、非法 UTF-8、同一对象内重复键与根后多余内容；</li>
 *   <li>拒绝顶层非对象/空对象、属性值为 {@code null}/空数组/空对象、以及 {@code state} 等任何未知顶层键或未知确认依据子键；</li>
 *   <li>严格按固定参数先后检查词法与确认依据（{@code expected_preview}、{@code expected_current}）结构与取值。</li>
 * </ul>
 */
public final class ExecutionPlanRequestParser {

    private static final List<String> PREVIEW_REQUIRED_KEYS = List.of("entry_type");
    private static final List<String> PREPARE_REQUIRED_KEYS = List.of("stage", "entry_type", "expected_preview");
    private static final List<String> EXPECTED_PREVIEW_REQUIRED_KEYS = List.of("entry_type", "plan_json");
    private static final List<String> VOID_REQUIRED_KEYS = List.of("execution_id", "expected_current");
    private static final Set<String> VOID_OPTIONAL_KEYS = Set.of("superseded_by");
    private static final List<String> EXPECTED_CURRENT_REQUIRED_KEYS = List.of("stage", "entry_type", "status");

    public record PreviewRequest(StaticTypeRef entryType) {
    }

    public record ExpectedPreview(String entryType, String planJson) {
    }

    public record PrepareRequest(String stage, StaticTypeRef entryType, ExpectedPreview expectedPreview) {
    }

    public record ExpectedCurrent(String stage, String entryType, ExecutionStatus status) {
    }

    public record VoidRequest(String executionId, String supersededBy, ExpectedCurrent expectedCurrent) {
    }

    private ExecutionPlanRequestParser() {
    }

    public static PreviewRequest readPreviewRequest(byte[] rawBody) {
        RawJsonValue root = decodeAndParseStrictJson(rawBody);
        RawObject obj = validateObjectLayer1(root, PREVIEW_REQUIRED_KEYS, Set.of(), Set.of());

        RawJsonValue entryNode = obj.get("entry_type");
        if (!(entryNode instanceof RawString entryStr)) {
            throw new LinkException(LinkErrorCode.TYPE_INVALID, "entry_type 必须是字符串");
        }
        StaticTypeRef entryRef = LinkRuntimeService.parseVersionedStaticEntryType(entryStr.value());
        return new PreviewRequest(entryRef);
    }

    public static PrepareRequest readPrepareRequest(byte[] rawBody) {
        RawJsonValue root = decodeAndParseStrictJson(rawBody);
        RawObject obj = validateObjectLayer1(root, PREPARE_REQUIRED_KEYS, Set.of(), Set.of("expected_preview"));

        // ① 先查 stage 标识符词法
        RawJsonValue stageNode = obj.get("stage");
        if (!(stageNode instanceof RawString stageStr) || !LexChars.isIdentifier(stageStr.value())) {
            throw new LinkException(LinkErrorCode.IDENTIFIER_INVALID, "环节标识 stage 词法不合法");
        }

        // ② 再查 entry_type 静态带版本类型名词法
        RawJsonValue entryNode = obj.get("entry_type");
        if (!(entryNode instanceof RawString entryStr)) {
            throw new LinkException(LinkErrorCode.TYPE_INVALID, "entry_type 必须是字符串");
        }
        StaticTypeRef entryRef = LinkRuntimeService.parseVersionedStaticEntryType(entryStr.value());

        // ③ 再查 expected_preview 子对象结构、键与取值
        RawObject previewObj = validateObjectLayer1(
                obj.get("expected_preview"),
                EXPECTED_PREVIEW_REQUIRED_KEYS,
                Set.of(),
                Set.of()
        );
        RawJsonValue expEntryNode = previewObj.get("entry_type");
        if (!(expEntryNode instanceof RawString expEntryStr) || !expEntryStr.value().equals(entryStr.value())) {
            throw new LinkException(
                    LinkErrorCode.FORMAT_VALUE_INVALID,
                    "expected_preview.entry_type 必须与顶层 entry_type 逐字一致"
            );
        }
        RawJsonValue expPlanNode = previewObj.get("plan_json");
        if (!(expPlanNode instanceof RawString expPlanStr) || !LexChars.hasNonWhiteSpace(expPlanStr.value())) {
            throw new LinkException(
                    LinkErrorCode.FORMAT_VALUE_INVALID,
                    "expected_preview.plan_json 必须是非空白字符串"
            );
        }

        return new PrepareRequest(
                stageStr.value(),
                entryRef,
                new ExpectedPreview(expEntryStr.value(), expPlanStr.value())
        );
    }

    public static VoidRequest readVoidRequest(byte[] rawBody) {
        RawJsonValue root = decodeAndParseStrictJson(rawBody);
        RawObject obj = validateObjectLayer1(root, VOID_REQUIRED_KEYS, VOID_OPTIONAL_KEYS, Set.of("expected_current"));

        // ① 先查 execution_id 实例标识词法
        RawJsonValue eidNode = obj.get("execution_id");
        if (!(eidNode instanceof RawString eidStr) || !LexChars.isInstanceId(eidStr.value())) {
            throw new LinkException(LinkErrorCode.EXECUTION_ID_INVALID, "execution_id 实例标识词法不合法");
        }

        // ② 若给出 superseded_by，查词法及自指取代
        String supersededBy = null;
        if (obj.has("superseded_by")) {
            RawJsonValue sbNode = obj.get("superseded_by");
            if (!(sbNode instanceof RawString sbStr) || !LexChars.isInstanceId(sbStr.value())) {
                throw new LinkException(LinkErrorCode.EXECUTION_ID_INVALID, "superseded_by 实例标识词法不合法");
            }
            if (sbStr.value().equals(eidStr.value())) {
                throw new LinkException(LinkErrorCode.FORMAT_VALUE_INVALID, "superseded_by 不能指向自身");
            }
            supersededBy = sbStr.value();
        }

        // ③ 再查 expected_current 子对象结构、键与取值
        RawObject curObj = validateObjectLayer1(
                obj.get("expected_current"),
                EXPECTED_CURRENT_REQUIRED_KEYS,
                Set.of(),
                Set.of()
        );
        RawJsonValue stageNode = curObj.get("stage");
        if (!(stageNode instanceof RawString stageStr) || !LexChars.isIdentifier(stageStr.value())) {
            throw new LinkException(
                    LinkErrorCode.FORMAT_VALUE_INVALID,
                    "expected_current.stage 必须是合法的环节标识符"
            );
        }
        RawJsonValue entryNode = curObj.get("entry_type");
        if (!(entryNode instanceof RawString entryStr) || !isValidVersionedStaticType(entryStr.value())) {
            throw new LinkException(
                    LinkErrorCode.FORMAT_VALUE_INVALID,
                    "expected_current.entry_type 必须是合法的带版本静态类型名"
            );
        }
        RawJsonValue statusNode = curObj.get("status");
        if (!(statusNode instanceof RawString statusStr)) {
            throw new LinkException(
                    LinkErrorCode.FORMAT_VALUE_INVALID,
                    "expected_current.status 必须是合法的执行状态名称"
            );
        }
        ExecutionStatus expectedStatus;
        try {
            expectedStatus = ExecutionStatus.fromLabel(statusStr.value());
        } catch (IllegalArgumentException ex) {
            throw new LinkException(
                    LinkErrorCode.FORMAT_VALUE_INVALID,
                    "expected_current.status 不是合法的执行状态名称: " + statusStr.value(),
                    ex
            );
        }

        return new VoidRequest(
                eidStr.value(),
                supersededBy,
                new ExpectedCurrent(stageStr.value(), entryStr.value(), expectedStatus)
        );
    }

    private static RawJsonValue decodeAndParseStrictJson(byte[] rawBody) {
        try {
            String jsonText = TypeLibraryRequestParser.decodeStrictUtf8(rawBody);
            return TypePackageReader.parseStrictJson(jsonText);
        } catch (ModelFormatException ex) {
            throw new LinkException(LinkErrorCode.FORMAT_STRUCTURE_INVALID, ex.getMessage(), ex);
        }
    }

    private static RawObject validateObjectLayer1(
            RawJsonValue node,
            List<String> requiredKeys,
            Set<String> optionalKeys,
            Set<String> objectTypedKeys
    ) {
        if (!(node instanceof RawObject obj) || obj.fields().isEmpty()) {
            throw new LinkException(LinkErrorCode.FORMAT_STRUCTURE_INVALID, "期望非空 JSON 对象");
        }
        for (Map.Entry<String, RawJsonValue> entry : obj.fields().entrySet()) {
            String key = entry.getKey();
            if (!requiredKeys.contains(key) && !optionalKeys.contains(key)) {
                continue;
            }
            RawJsonValue val = entry.getValue();
            if (val instanceof RawNull
                    || (val instanceof RawArray arr && arr.elements().isEmpty())
                    || (val instanceof RawObject sub && sub.fields().isEmpty())) {
                throw new LinkException(
                        LinkErrorCode.FORMAT_STRUCTURE_INVALID,
                        "请求字段值不能为 null、空数组或空对象: " + key
                );
            }
        }
        for (String objKey : objectTypedKeys) {
            if (obj.has(objKey) && !(obj.get(objKey) instanceof RawObject)) {
                throw new LinkException(
                        LinkErrorCode.FORMAT_STRUCTURE_INVALID,
                        "字段 " + objKey + " 的值必须是 JSON 对象"
                );
            }
        }
        for (String key : obj.fields().keySet()) {
            if (!requiredKeys.contains(key) && !optionalKeys.contains(key)) {
                throw new LinkException(LinkErrorCode.FORMAT_KEY_UNKNOWN, "请求包含未声明的字段: " + key);
            }
        }
        for (String req : requiredKeys) {
            if (!obj.has(req)) {
                throw new LinkException(LinkErrorCode.FORMAT_KEY_MISSING, "请求缺少必填字段: " + req);
            }
        }
        return obj;
    }

    private static boolean isValidVersionedStaticType(String text) {
        if (text == null) {
            return false;
        }
        try {
            TypeRef parsed = TypeRef.parse(text);
            return parsed instanceof StaticTypeRef st && st.version() != null;
        } catch (LexException ex) {
            return false;
        }
    }
}
