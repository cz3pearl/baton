package me.mzj.baton.execution;

import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.MaterialPosition;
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
import me.mzj.baton.lang.run.RawDocInput;
import me.mzj.baton.lang.run.RunErrorCode;
import me.mzj.baton.lang.run.RunException;
import me.mzj.baton.lang.run.RunRuntimeService;
import me.mzj.baton.lang.src.MaterialSourceKind;
import me.mzj.baton.lang.src.SrcErrorCode;
import me.mzj.baton.lang.src.SrcException;
import me.mzj.baton.lang.src.SrcRuntimeService;
import me.mzj.baton.typelibrary.TypeLibraryRequestParser;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 链接、执行计划与阶段 5/6 执行运行接口请求体严格解析器（计划 3.4、5.9、6.2 & 6.4，对齐 {@code docs/design/execution-plan-api.md}）：
 * <ul>
 *   <li>同源复用 {@link TypeLibraryRequestParser#decodeStrictUtf8(byte[])} 与
 *       {@link TypePackageReader#parseStrictJson(String)}，拒绝空体、BOM、非法 UTF-8、同一对象内重复键与根后多余内容；</li>
 *   <li>拒绝顶层非对象/空对象、已声明键属性值为 {@code null}/空数组/空对象、以及
 *       {@code state}/{@code step_script}/{@code fake_ai}/{@code prompt_version}/{@code root_params}
 *       等任何未知顶层键或未知确认依据子键；</li>
 *   <li>严格按固定参数先后检查词法、确认依据（{@code expected_preview}、{@code expected_current}）、启动素材（{@code raw_docs} / {@code materials}）、
 *       待引导问题与补充回答/记暂缺参数及可选模型实例标识。</li>
 * </ul>
 */
public final class ExecutionPlanRequestParser {

    private static final Pattern MODEL_INSTANCE_KEY_PATTERN =
            Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$");

    private static final List<String> PREVIEW_REQUIRED_KEYS = List.of("entry_type");
    private static final List<String> PREPARE_REQUIRED_KEYS = List.of("stage", "entry_type", "expected_preview");
    private static final List<String> EXPECTED_PREVIEW_REQUIRED_KEYS = List.of("entry_type", "plan_json");
    private static final List<String> VOID_REQUIRED_KEYS = List.of("execution_id", "expected_current");
    private static final Set<String> VOID_OPTIONAL_KEYS = Set.of("superseded_by");
    private static final List<String> START_REQUIRED_KEYS = List.of("execution_id", "expected_current");
    private static final Set<String> START_OPTIONAL_KEYS = Set.of("raw_docs", "materials", "model_instance");
    private static final List<String> RESUME_REQUIRED_KEYS = List.of("execution_id", "expected_current");
    private static final Set<String> RESUME_OPTIONAL_KEYS = Set.of("model_instance");
    private static final List<String> GUIDE_QUESTION_REQUIRED_KEYS = List.of("execution_id", "expected_current");
    private static final Set<String> GUIDE_QUESTION_OPTIONAL_KEYS = Set.of("model_instance");
    private static final List<String> ANSWER_REQUIRED_KEYS = List.of(
            "execution_id",
            "expected_current",
            "problem_id",
            "asking_field",
            "question_text",
            "answer_text"
    );
    private static final Set<String> ANSWER_OPTIONAL_KEYS = Set.of("model_instance");
    private static final List<String> MARK_MISSING_TEMP_REQUIRED_KEYS = List.of(
            "execution_id",
            "expected_current",
            "problem_id",
            "provided_by",
            "provide_when"
    );
    private static final Set<String> MARK_MISSING_TEMP_OPTIONAL_KEYS = Set.of("model_instance");
    private static final List<String> CONFIRM_MISSING_TEMP_REQUIRED_KEYS = List.of(
            "execution_id",
            "expected_current",
            "decision",
            "expected_missing_fields",
            "expected_deferred_checks"
    );
    private static final List<String> EXPECTED_CURRENT_REQUIRED_KEYS = List.of("stage", "entry_type", "status");
    private static final Set<String> RAW_DOC_OBJECT_ALLOWED_KEYS = Set.of("content", "source");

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

    public record StartRequest(
            String executionId,
            ExpectedCurrent expectedCurrent,
            List<RawDocInput> rawDocs,
            List<String> materials,
            String modelInstance
    ) {
    }

    public record ResumeRequest(
            String executionId,
            ExpectedCurrent expectedCurrent,
            String modelInstance
    ) {
    }

    public record GuideQuestionRequest(
            String executionId,
            ExpectedCurrent expectedCurrent,
            String modelInstance
    ) {
    }

    public record AnswerRequest(
            String executionId,
            ExpectedCurrent expectedCurrent,
            String problemId,
            String askingField,
            String questionText,
            String answerText,
            String modelInstance
    ) {
    }

    public record MarkMissingTempRequest(
            String executionId,
            ExpectedCurrent expectedCurrent,
            String problemId,
            String providedBy,
            String provideWhen,
            String modelInstance
    ) {
    }

    public record ConfirmMissingTempRequest(
            String executionId,
            ExpectedCurrent expectedCurrent,
            String decision,
            List<String> expectedMissingFields,
            List<String> expectedDeferredChecks
    ) {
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
        String executionId = parseExecutionIdField(obj.get("execution_id"), "execution_id 实例标识词法不合法");

        // ② 若给出 superseded_by，查词法及自指取代
        String supersededBy = null;
        if (obj.has("superseded_by")) {
            String sbVal = parseExecutionIdField(obj.get("superseded_by"), "superseded_by 实例标识词法不合法");
            if (sbVal.equals(executionId)) {
                throw new LinkException(LinkErrorCode.FORMAT_VALUE_INVALID, "superseded_by 不能指向自身");
            }
            supersededBy = sbVal;
        }

        // ③ 再查 expected_current 子对象结构、键与取值
        ExpectedCurrent expectedCurrent = parseExpectedCurrentObject(obj.get("expected_current"));

        return new VoidRequest(executionId, supersededBy, expectedCurrent);
    }

    public static StartRequest readStartRequest(byte[] rawBody) {
        RawJsonValue root = decodeAndParseStrictJson(rawBody);
        RawObject obj = validateObjectLayer1(
                root,
                START_REQUIRED_KEYS,
                START_OPTIONAL_KEYS,
                Set.of("expected_current")
        );

        // 第 1 层末尾：raw_docs 与 materials 二选一互斥检查（对齐 reference_run.py#_check_start_body_layer1）
        boolean hasRawDocs = obj.has("raw_docs");
        boolean hasMaterials = obj.has("materials");
        if (!hasRawDocs && !hasMaterials) {
            throw new LinkException(LinkErrorCode.FORMAT_KEY_MISSING, "raw_docs 与 materials 必须二选一提供");
        }
        if (hasRawDocs && hasMaterials) {
            throw new LinkException(LinkErrorCode.FORMAT_STRUCTURE_INVALID, "raw_docs 与 materials 互斥，不能同时提供");
        }

        // 第 2 层 ①：execution_id 实例标识词法
        String executionId = parseExecutionIdField(obj.get("execution_id"), "execution_id 实例标识词法不合法");

        // 第 2 层 ②：expected_current 子对象结构、键与取值
        ExpectedCurrent expectedCurrent = parseExpectedCurrentObject(obj.get("expected_current"));

        // 第 2 层 ③：raw_docs 或 materials（对齐 reference_run.py#_validate_raw_docs_or_materials_layer2 与 RunCapabilities）
        List<RawDocInput> parsedRawDocs = null;
        List<String> parsedMaterials = null;
        if (hasRawDocs) {
            parsedRawDocs = parseRawDocsLayer2(obj.get("raw_docs"));
        } else {
            parsedMaterials = parseMaterialsLayer2(obj.get("materials"));
        }

        // 第 2 层 ④：可选 model_instance 词法
        String modelInstance = parseOptionalModelInstance(obj);

        return new StartRequest(
                executionId,
                expectedCurrent,
                parsedRawDocs,
                parsedMaterials,
                modelInstance
        );
    }

    public static ResumeRequest readResumeRequest(byte[] rawBody) {
        RawJsonValue root = decodeAndParseStrictJson(rawBody);
        RawObject obj = validateObjectLayer1(
                root,
                RESUME_REQUIRED_KEYS,
                RESUME_OPTIONAL_KEYS,
                Set.of("expected_current")
        );

        // 第 2 层 ①：execution_id 实例标识词法
        String executionId = parseExecutionIdField(obj.get("execution_id"), "execution_id 实例标识词法不合法");

        // 第 2 层 ②：expected_current 子对象结构、键与取值
        ExpectedCurrent expectedCurrent = parseExpectedCurrentObject(obj.get("expected_current"));

        // 第 2 层 ③：可选 model_instance 词法
        String modelInstance = parseOptionalModelInstance(obj);

        return new ResumeRequest(executionId, expectedCurrent, modelInstance);
    }

    public static GuideQuestionRequest readGuideQuestionRequest(byte[] rawBody) {
        RawJsonValue root = decodeAndParseStrictJson(rawBody);
        RawObject obj = validateObjectLayer1(
                root,
                GUIDE_QUESTION_REQUIRED_KEYS,
                GUIDE_QUESTION_OPTIONAL_KEYS,
                Set.of("expected_current")
        );

        // 第 2 层 ①：execution_id 实例标识词法
        String executionId = parseExecutionIdField(obj.get("execution_id"), "execution_id 实例标识词法不合法");

        // 第 2 层 ②：expected_current 子对象结构、键与取值
        ExpectedCurrent expectedCurrent = parseExpectedCurrentObject(obj.get("expected_current"));

        // 第 2 层 ③：可选 model_instance 词法
        String modelInstance = parseOptionalModelInstance(obj);

        return new GuideQuestionRequest(executionId, expectedCurrent, modelInstance);
    }

    public static AnswerRequest readAnswerRequest(byte[] rawBody) {
        RawJsonValue root = decodeAndParseStrictJson(rawBody);
        RawObject obj = validateObjectLayer1(
                root,
                ANSWER_REQUIRED_KEYS,
                ANSWER_OPTIONAL_KEYS,
                Set.of("expected_current")
        );

        // 第 2 层 ①：execution_id 实例标识词法
        String executionId = parseExecutionIdField(obj.get("execution_id"), "execution_id 实例标识词法不合法");

        // 第 2 层 ②：expected_current 子对象结构、键与取值
        ExpectedCurrent expectedCurrent = parseExpectedCurrentObject(obj.get("expected_current"));

        // 第 2 层 ③：problem_id 词法（p<正整数>）
        String problemId = parseRequiredProblemIdField(obj.get("problem_id"));

        // 第 2 层 ④：asking_field 字段标识符词法
        String askingField = parseRequiredIdentifierField(obj.get("asking_field"), "asking_field 字段标识符词法不合法");

        // 第 2 层 ⑤：question_text 非空白且无控制字符
        String questionText = parseRequiredQuestionTextField(obj.get("question_text"));

        // 第 2 层 ⑥：answer_text 非空有效素材文档正文（无 NUL）
        String answerText = parseRequiredAnswerTextField(obj.get("answer_text"));

        // 第 2 层 ⑦：可选 model_instance 词法
        String modelInstance = parseOptionalModelInstance(obj);

        return new AnswerRequest(
                executionId,
                expectedCurrent,
                problemId,
                askingField,
                questionText,
                answerText,
                modelInstance
        );
    }

    public static MarkMissingTempRequest readMarkMissingTempRequest(byte[] rawBody) {
        RawJsonValue root = decodeAndParseStrictJson(rawBody);
        RawObject obj = validateObjectLayer1(
                root,
                MARK_MISSING_TEMP_REQUIRED_KEYS,
                MARK_MISSING_TEMP_OPTIONAL_KEYS,
                Set.of("expected_current")
        );

        // 第 2 层 ①：execution_id 实例标识词法
        String executionId = parseExecutionIdField(obj.get("execution_id"), "execution_id 实例标识词法不合法");

        // 第 2 层 ②：expected_current 子对象结构、键与取值
        ExpectedCurrent expectedCurrent = parseExpectedCurrentObject(obj.get("expected_current"));

        // 第 2 层 ③：problem_id 词法（p<正整数>）
        String problemId = parseRequiredProblemIdField(obj.get("problem_id"));

        // 第 2 层 ④：provided_by 与 provide_when 无换行无双引号非空普通文本
        RawJsonValue byNode = obj.get("provided_by");
        RawJsonValue whenNode = obj.get("provide_when");
        if (!(byNode instanceof RawString byStr) || !(whenNode instanceof RawString whenStr)) {
            throw new RunException(
                    RunErrorCode.FORMAT_VALUE_INVALID,
                    "provided_by 与 provide_when 必须为不含英文双引号的合法非空普通文本"
            );
        }
        RunRuntimeService.validateMissingMetaLayer2(byStr.value(), whenStr.value());

        // 第 2 层 ⑤：可选 model_instance 词法
        String modelInstance = parseOptionalModelInstance(obj);

        return new MarkMissingTempRequest(
                executionId,
                expectedCurrent,
                problemId,
                byStr.value(),
                whenStr.value(),
                modelInstance
        );
    }

    public static ConfirmMissingTempRequest readConfirmMissingTempRequest(byte[] rawBody) {
        RawJsonValue root = decodeAndParseStrictJson(rawBody);
        RawObject obj = validateObjectLayer1(
                root,
                CONFIRM_MISSING_TEMP_REQUIRED_KEYS,
                Set.of(),
                Set.of("expected_current"),
                Set.of("expected_deferred_checks")
        );

        // 第 2 层 ①：execution_id 实例标识词法
        String executionId = parseExecutionIdField(obj.get("execution_id"), "execution_id 实例标识词法不合法");

        // 第 2 层 ②：expected_current 子对象结构、键与取值
        ExpectedCurrent expectedCurrent = parseExpectedCurrentObject(obj.get("expected_current"));

        // 第 2 层 ③：decision 枚举（"确认完成" 或 "放弃"）
        RawJsonValue decisionNode = obj.get("decision");
        if (!(decisionNode instanceof RawString decisionStr)
                || (!"确认完成".equals(decisionStr.value()) && !"放弃".equals(decisionStr.value()))) {
            throw new RunException(
                    RunErrorCode.FORMAT_VALUE_INVALID,
                    "decision 必须为 '确认完成' 或 '放弃'"
            );
        }
        String decision = decisionStr.value();

        // 第 2 层 ④：expected_missing_fields（数组结构 -> 首遍词法 INSTANCE_POSITION_INVALID -> 次遍字段级与去重 FORMAT_VALUE_INVALID）
        RawJsonValue mfNode = obj.get("expected_missing_fields");
        if (!(mfNode instanceof RawArray mfArr)) {
            throw new RunException(
                    RunErrorCode.FORMAT_STRUCTURE_INVALID,
                    "expected_missing_fields 必须是 JSON 数组"
            );
        }
        List<RawJsonValue> mfElems = mfArr.elements();
        List<String> expectedMissingFields = new ArrayList<>(mfElems.size());
        for (int i = 0; i < mfElems.size(); i++) {
            if (!(mfElems.get(i) instanceof RawString strElem)) {
                throw new RunException(
                        RunErrorCode.INSTANCE_POSITION_INVALID,
                        "expected_missing_fields[" + i + "] 必须是实例位置字符串"
                );
            }
            expectedMissingFields.add(strElem.value());
        }
        RunRuntimeService.validateConfirmMissingTempLayer2Args(
                executionId,
                decision,
                expectedMissingFields,
                List.of()
        );

        // 第 2 层 ⑤：expected_deferred_checks（数组结构 -> 首遍词法 DEF_POSITION_INVALID -> 次遍校验成员与去重 FORMAT_VALUE_INVALID）
        RawJsonValue dcNode = obj.get("expected_deferred_checks");
        if (!(dcNode instanceof RawArray dcArr)) {
            throw new RunException(
                    RunErrorCode.FORMAT_STRUCTURE_INVALID,
                    "expected_deferred_checks 必须是 JSON 数组"
            );
        }
        List<RawJsonValue> dcElems = dcArr.elements();
        List<String> expectedDeferredChecks = new ArrayList<>(dcElems.size());
        for (int i = 0; i < dcElems.size(); i++) {
            if (!(dcElems.get(i) instanceof RawString strElem)) {
                throw new RunException(
                        RunErrorCode.DEF_POSITION_INVALID,
                        "expected_deferred_checks[" + i + "] 必须是定义位置字符串"
                );
            }
            expectedDeferredChecks.add(strElem.value());
        }
        RunRuntimeService.validateConfirmMissingTempLayer2Args(
                executionId,
                decision,
                expectedMissingFields,
                expectedDeferredChecks
        );

        return new ConfirmMissingTempRequest(
                executionId,
                expectedCurrent,
                decision,
                List.copyOf(expectedMissingFields),
                List.copyOf(expectedDeferredChecks)
        );
    }

    private static String parseRequiredProblemIdField(RawJsonValue node) {
        if (!(node instanceof RawString str)) {
            throw new RunException(RunErrorCode.PROBLEM_ID_INVALID, "problem_id 必须是字符串");
        }
        RunRuntimeService.requireProblemIdLexical(str.value());
        return str.value();
    }

    private static String parseRequiredIdentifierField(RawJsonValue node, String errorMessage) {
        if (!(node instanceof RawString str)) {
            throw new RunException(RunErrorCode.IDENTIFIER_INVALID, errorMessage);
        }
        RunRuntimeService.requireIdentifierLexical(str.value());
        return str.value();
    }

    private static String parseRequiredQuestionTextField(RawJsonValue node) {
        if (!(node instanceof RawString str)) {
            throw new RunException(RunErrorCode.FORMAT_VALUE_INVALID, "question_text 必须是字符串");
        }
        RunRuntimeService.validateQuestionTextLayer2(str.value());
        return str.value();
    }

    private static String parseRequiredAnswerTextField(RawJsonValue node) {
        if (!(node instanceof RawString str)) {
            throw new RunException(RunErrorCode.MATERIAL_CONTENT_EMPTY, "answer_text 必须是有效文本字符串");
        }
        RunRuntimeService.validateAnswerTextLayer2(str.value());
        return str.value();
    }

    private static String parseExecutionIdField(RawJsonValue node, String errorMessage) {
        if (!(node instanceof RawString str) || !LexChars.isInstanceId(str.value())) {
            throw new LinkException(LinkErrorCode.EXECUTION_ID_INVALID, errorMessage);
        }
        return str.value();
    }

    private static ExpectedCurrent parseExpectedCurrentObject(RawJsonValue curRaw) {
        RawObject curObj = validateObjectLayer1(
                curRaw,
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
        return new ExpectedCurrent(stageStr.value(), entryStr.value(), expectedStatus);
    }

    private static List<RawDocInput> parseRawDocsLayer2(RawJsonValue rawDocsNode) {
        if (!(rawDocsNode instanceof RawArray rawDocsArr)) {
            throw new RunException(RunErrorCode.FORMAT_VALUE_INVALID, "raw_docs 必须是 JSON 数组");
        }
        List<RawJsonValue> elements = rawDocsArr.elements();
        List<RawDocInput> out = new ArrayList<>(elements.size());
        for (int i = 0; i < elements.size(); i++) {
            RawJsonValue elem = elements.get(i);
            if (elem instanceof RawNull) {
                throw new RunException(RunErrorCode.FORMAT_STRUCTURE_INVALID, "raw_docs[" + i + "] 不能为 null");
            }
            if (elem instanceof RawString strElem) {
                validateDocContentText(strElem.value());
                out.add(RawDocInput.of(strElem.value()));
            } else if (elem instanceof RawObject objElem) {
                if (objElem.fields().isEmpty()) {
                    throw new RunException(
                            RunErrorCode.FORMAT_STRUCTURE_INVALID,
                            "raw_docs[" + i + "] 对象不能为空"
                    );
                }
                for (Map.Entry<String, RawJsonValue> entry : objElem.fields().entrySet()) {
                    RawJsonValue val = entry.getValue();
                    if (val instanceof RawNull
                            || (val instanceof RawArray arr && arr.elements().isEmpty())
                            || (val instanceof RawObject sub && sub.fields().isEmpty())) {
                        throw new RunException(
                                RunErrorCode.FORMAT_STRUCTURE_INVALID,
                                "raw_docs[" + i + "] 字段值不能为 null、空数组或空对象: " + entry.getKey()
                        );
                    }
                }
                for (String key : objElem.fields().keySet()) {
                    if (!RAW_DOC_OBJECT_ALLOWED_KEYS.contains(key)) {
                        throw new RunException(
                                RunErrorCode.FORMAT_KEY_UNKNOWN,
                                "raw_docs[" + i + "] 含未知键: " + key
                        );
                    }
                }
                if (!objElem.has("content")) {
                    throw new RunException(
                            RunErrorCode.FORMAT_KEY_MISSING,
                            "raw_docs[" + i + "] 缺少必填键 content"
                    );
                }
                String source = RawDocInput.DEFAULT_SOURCE_LABEL;
                if (objElem.has("source")) {
                    RawJsonValue srcNode = objElem.get("source");
                    if (!(srcNode instanceof RawString srcStr)
                            || MaterialSourceKind.tryFromLabel(srcStr.value()).isEmpty()) {
                        throw new RunException(
                                RunErrorCode.FORMAT_VALUE_INVALID,
                                "raw_docs[" + i + "].source 取值不合法"
                        );
                    }
                    source = srcStr.value();
                }
                RawJsonValue contentNode = objElem.get("content");
                if (!(contentNode instanceof RawString contentStr)) {
                    throw new RunException(
                            RunErrorCode.MATERIAL_CONTENT_EMPTY,
                            "raw_docs[" + i + "].content 必须是非空有效文本"
                    );
                }
                validateDocContentText(contentStr.value());
                out.add(RawDocInput.of(source, contentStr.value()));
            } else {
                throw new RunException(
                        RunErrorCode.FORMAT_VALUE_INVALID,
                        "raw_docs[" + i + "] 必须是字符串或对象"
                );
            }
        }
        return List.copyOf(out);
    }

    private static void validateDocContentText(String content) {
        try {
            SrcRuntimeService.validateAndCountCodePoints(content);
        } catch (SrcException ex) {
            if (ex.code() == SrcErrorCode.MATERIAL_CONTENT_EMPTY) {
                throw new RunException(RunErrorCode.MATERIAL_CONTENT_EMPTY, ex.getMessage(), ex);
            }
            throw new IllegalStateException("校验文档正文出现未预期 SrcErrorCode: " + ex.code(), ex);
        }
    }

    private static List<String> parseMaterialsLayer2(RawJsonValue matsNode) {
        if (!(matsNode instanceof RawArray matsArr)) {
            throw new RunException(RunErrorCode.FORMAT_VALUE_INVALID, "materials 必须是 JSON 数组");
        }
        List<RawJsonValue> elements = matsArr.elements();
        List<String> out = new ArrayList<>(elements.size());
        for (int i = 0; i < elements.size(); i++) {
            RawJsonValue mpNode = elements.get(i);
            if (!(mpNode instanceof RawString mpStr)) {
                throw new RunException(
                        RunErrorCode.MATERIAL_POSITION_INVALID,
                        "materials[" + i + "] 必须是素材位置字符串"
                );
            }
            try {
                MaterialPosition.parse(mpStr.value());
            } catch (LexException ex) {
                throw new RunException(
                        RunErrorCode.MATERIAL_POSITION_INVALID,
                        "materials[" + i + "] 素材位置词法不合法: " + mpStr.value(),
                        ex
                );
            }
            out.add(mpStr.value());
        }
        return List.copyOf(out);
    }

    private static String parseOptionalModelInstance(RawObject obj) {
        if (!obj.has("model_instance")) {
            return null;
        }
        RawJsonValue miNode = obj.get("model_instance");
        if (!(miNode instanceof RawString miStr)
                || !MODEL_INSTANCE_KEY_PATTERN.matcher(miStr.value()).matches()) {
            throw new RunException(
                    RunErrorCode.FORMAT_VALUE_INVALID,
                    "model_instance 标识词法不合法（须以字母或数字开头，仅允许字母、数字、点、下划线、短横线，长度 1..64）"
            );
        }
        return miStr.value();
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
        return validateObjectLayer1(node, requiredKeys, optionalKeys, objectTypedKeys, Set.of());
    }

    private static RawObject validateObjectLayer1(
            RawJsonValue node,
            List<String> requiredKeys,
            Set<String> optionalKeys,
            Set<String> objectTypedKeys,
            Set<String> allowEmptyArrayKeys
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
                    || (val instanceof RawArray arr && arr.elements().isEmpty() && !allowEmptyArrayKeys.contains(key))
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
