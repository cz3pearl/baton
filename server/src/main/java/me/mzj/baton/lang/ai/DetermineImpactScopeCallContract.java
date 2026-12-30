package me.mzj.baton.lang.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.inst.InstRuntimeService;
import me.mzj.baton.lang.lex.InstancePosition;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.src.SrcException;
import me.mzj.baton.lang.src.SrcRuntimeService;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 步骤 6.3 {@code "影响范围判定"}（{@link AiCallKind#DETERMINE_IMPACT_SCOPE}）的固定输入、跨输入固定 JSON 输出校验、
 * 去实例标识缓存指纹与跨执行 {@code target_position} 缓存重绑定契约实现
 * （规范五、13，第六部分，{@code docs/tests/README.md} 三、10（三））。
 */
public final class DetermineImpactScopeCallContract implements AiCallContract {

    public static final DetermineImpactScopeCallContract INSTANCE = new DetermineImpactScopeCallContract();
    public static final String DEFAULT_PROMPT_VERSION = "v1";

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private static final Set<String> INPUT_EXACT_KEYS = Set.of(
            "annotation_text",
            "question_text",
            "instances"
    );

    private static final List<String> INPUT_REQUIRED_KEYS = List.of(
            "annotation_text",
            "question_text",
            "instances"
    );

    private static final Set<String> INSTANCE_ITEM_ALLOWED_KEYS = Set.of(
            "position",
            "type_name",
            "type_description",
            "rendered_sentence"
    );

    private static final List<String> INSTANCE_ITEM_REQUIRED_KEYS = List.of(
            "position",
            "type_name",
            "rendered_sentence"
    );

    private static final Set<String> NO_PROPAGATE_OUTPUT_EXACT_KEYS = Set.of(
            "propagate",
            "reason"
    );

    private static final List<String> NO_PROPAGATE_OUTPUT_REQUIRED_KEYS = List.of(
            "propagate",
            "reason"
    );

    private static final Set<String> PROPAGATE_OUTPUT_EXACT_KEYS = Set.of(
            "propagate",
            "target_position",
            "evidence_quotes",
            "reason"
    );

    private static final List<String> PROPAGATE_OUTPUT_REQUIRED_KEYS = List.of(
            "propagate",
            "target_position",
            "evidence_quotes",
            "reason"
    );

    private DetermineImpactScopeCallContract() {
    }

    @Override
    public AiCallKind kind() {
        return AiCallKind.DETERMINE_IMPACT_SCOPE;
    }

    @Override
    public String defaultPromptVersion() {
        return DEFAULT_PROMPT_VERSION;
    }

    @Override
    public ObjectNode validateAndCanonicalizeInput(JsonNode rawInput) {
        VerifyLookbackAttributionCallContract.checkDictKeys(
                rawInput,
                INPUT_EXACT_KEYS,
                INPUT_REQUIRED_KEYS,
                Set.of(),
                AiErrorCode.FORMAT_VALUE_INVALID,
                "影响范围判定固定输入"
        );

        // 1. annotation_text（非空白且不含 NUL 的文档正文，允许换行与英文双引号）
        JsonNode annNode = rawInput.get("annotation_text");
        if (annNode == null || !annNode.isTextual()) {
            throw invalidInput("annotation_text 必须是字符串");
        }
        try {
            SrcRuntimeService.validateAndCountCodePoints(annNode.textValue());
        } catch (SrcException ex) {
            throw invalidInput("annotation_text 正文不合法: " + ex.getMessage());
        }

        // 2. question_text（单行非空白、无控制字符，允许英文双引号）
        JsonNode qNode = rawInput.get("question_text");
        if (qNode == null
                || !qNode.isTextual()
                || !InstRuntimeService.isPlainTextValid(qNode.textValue(), true)) {
            throw invalidInput("question_text 必须是非空白且无控制字符的单行文本");
        }

        // 3. instances（非空严格上层复合祖先链 [inst_0, ..., inst_d]）
        JsonNode instsRaw = rawInput.get("instances");
        if (instsRaw == null || !instsRaw.isArray() || instsRaw.isEmpty()) {
            throw invalidInput("instances 必须是非空数组");
        }

        ArrayNode canonInsts = NF.arrayNode(instsRaw.size());
        InstancePosition prevParsed = null;
        for (int i = 0; i < instsRaw.size(); i++) {
            JsonNode item = instsRaw.get(i);
            String where = "instances[" + i + "]";
            VerifyLookbackAttributionCallContract.checkDictKeys(
                    item,
                    INSTANCE_ITEM_ALLOWED_KEYS,
                    INSTANCE_ITEM_REQUIRED_KEYS,
                    Set.of(),
                    AiErrorCode.FORMAT_VALUE_INVALID,
                    where
            );

            JsonNode posNode = item.get("position");
            InstancePosition curParsed = parseCompositeInstancePosition(
                    posNode,
                    AiErrorCode.FORMAT_VALUE_INVALID,
                    where + ".position"
            );
            if (prevParsed != null && !isStrictAncestorPosition(curParsed, prevParsed)) {
                throw invalidInput(where + ".position 必须是前一项位置的严格上层复合祖先前缀: " + posNode.textValue());
            }
            prevParsed = curParsed;

            JsonNode tnameNode = item.get("type_name");
            if (tnameNode == null
                    || !tnameNode.isTextual()
                    || !InstRuntimeService.isPlainTextValid(tnameNode.textValue(), false)) {
                throw invalidInput(where + ".type_name 必须是不含英文双引号的合法普通文本");
            }

            ObjectNode canonItem = NF.objectNode();
            canonItem.put("position", posNode.textValue());
            canonItem.put("type_name", tnameNode.textValue());

            if (item.has("type_description")) {
                JsonNode tdescNode = item.get("type_description");
                if (tdescNode == null
                        || !tdescNode.isTextual()
                        || !InstRuntimeService.isPlainTextValid(tdescNode.textValue(), false)) {
                    throw invalidInput(where + ".type_description 必须是不含英文双引号的合法普通文本");
                }
                canonItem.put("type_description", tdescNode.textValue());
            }

            JsonNode rsNode = item.get("rendered_sentence");
            if (rsNode == null
                    || !rsNode.isTextual()
                    || !InstRuntimeService.isPlainTextValid(rsNode.textValue(), true)) {
                throw invalidInput(where + ".rendered_sentence 必须是非空白且无控制字符的单行文本");
            }
            canonItem.put("rendered_sentence", rsNode.textValue());

            canonInsts.add(canonItem);
        }

        ObjectNode out = NF.objectNode();
        out.put("annotation_text", annNode.textValue());
        out.put("question_text", qNode.textValue());
        out.set("instances", canonInsts);
        return out;
    }

    @Override
    public ObjectNode validateAndCanonicalizeOutput(String rawReplyText) {
        return validateAndCanonicalizeOutput(rawReplyText, null);
    }

    @Override
    public ObjectNode validateAndCanonicalizeOutput(String rawReplyText, JsonNode canonicalInput) {
        JsonNode obj = StrictJsonParser.parse(rawReplyText, AiErrorCode.AI_OUTPUT_INVALID);
        if (!obj.isObject() || !obj.has("propagate")) {
            throw invalidOutput("影响范围判定输出必须是包含布尔字段 propagate 的 JSON 对象");
        }
        JsonNode propNode = obj.get("propagate");
        if (propNode == null || !propNode.isBoolean()) {
            throw invalidOutput("影响范围判定输出 propagate 字段必须是布尔值");
        }

        if (!propNode.booleanValue()) {
            VerifyLookbackAttributionCallContract.checkDictKeys(
                    obj,
                    NO_PROPAGATE_OUTPUT_EXACT_KEYS,
                    NO_PROPAGATE_OUTPUT_REQUIRED_KEYS,
                    Set.of(),
                    AiErrorCode.AI_OUTPUT_INVALID,
                    "影响范围判定（不传递）输出"
            );
            JsonNode reasonNode = obj.get("reason");
            if (reasonNode == null
                    || !reasonNode.isTextual()
                    || !InstRuntimeService.isPlainTextValid(reasonNode.textValue(), false)) {
                throw invalidOutput("影响范围判定输出 reason 必须是不含英文双引号的合法普通文本");
            }
            ObjectNode out = NF.objectNode();
            out.put("propagate", false);
            out.put("reason", reasonNode.textValue());
            return out;
        }

        VerifyLookbackAttributionCallContract.checkDictKeys(
                obj,
                PROPAGATE_OUTPUT_EXACT_KEYS,
                PROPAGATE_OUTPUT_REQUIRED_KEYS,
                Set.of(),
                AiErrorCode.AI_OUTPUT_INVALID,
                "影响范围判定（向上传递）输出"
        );

        JsonNode targetPosNode = obj.get("target_position");
        parseCompositeInstancePosition(targetPosNode, AiErrorCode.AI_OUTPUT_INVALID, "target_position");
        String targetPos = targetPosNode.textValue();

        if (canonicalInput != null) {
            JsonNode instChain = canonicalInput.get("instances");
            if (instChain == null || !instChain.isArray() || instChain.size() < 2) {
                throw invalidOutput("输入 instances 仅含根实例（长度 < 2）时禁止返回 propagate=true");
            }
            boolean matchedStrictAncestor = false;
            for (int i = 1; i < instChain.size(); i++) {
                JsonNode ancPos = instChain.get(i).get("position");
                if (ancPos != null && ancPos.isTextual() && targetPos.equals(ancPos.textValue())) {
                    matchedStrictAncestor = true;
                    break;
                }
            }
            if (!matchedStrictAncestor) {
                throw invalidOutput("target_position 必须精确命中输入 instances[1..d] 中的某个严格上层复合祖先位置: " + targetPos);
            }
        }

        ArrayNode canonEvidenceQuotes = VerifyLookbackAttributionCallContract.validateQuotesList(
                obj.get("evidence_quotes"),
                AiErrorCode.AI_OUTPUT_INVALID,
                "影响范围判定输出 evidence_quotes"
        );

        JsonNode reasonNode = obj.get("reason");
        if (reasonNode == null
                || !reasonNode.isTextual()
                || !InstRuntimeService.isPlainTextValid(reasonNode.textValue(), false)) {
            throw invalidOutput("影响范围判定输出 reason 必须是不含英文双引号的合法普通文本");
        }

        ObjectNode out = NF.objectNode();
        out.put("propagate", true);
        out.put("target_position", targetPos);
        out.set("evidence_quotes", canonEvidenceQuotes);
        out.put("reason", reasonNode.textValue());
        return out;
    }

    @Override
    public ObjectNode stripInstanceIdsForFingerprint(JsonNode canonicalInput) {
        Objects.requireNonNull(canonicalInput, "canonicalInput");
        if (!canonicalInput.isObject()) {
            throw new IllegalArgumentException("canonicalInput 必须是 JSON 对象");
        }
        ObjectNode copied = ((ObjectNode) canonicalInput).deepCopy();
        JsonNode instancesNode = copied.get("instances");
        if (instancesNode != null && instancesNode.isArray()) {
            for (JsonNode item : instancesNode) {
                if (item != null && item.isObject()) {
                    ObjectNode itemObj = (ObjectNode) item;
                    JsonNode posNode = itemObj.get("position");
                    if (posNode != null && posNode.isTextual()) {
                        itemObj.put("position", AiCacheFingerprints.stripIdsIfPositionString(posNode.textValue()));
                    }
                }
            }
        }
        return copied;
    }

    @Override
    public JsonNode rebindCachedOutput(JsonNode cachedOutput, JsonNode realCanonicalInput) {
        Objects.requireNonNull(cachedOutput, "cachedOutput");
        JsonNode copied = cachedOutput.deepCopy();
        if (!copied.isObject()) {
            return copied;
        }
        ObjectNode rebound = (ObjectNode) copied;
        if (rebound.path("propagate").asBoolean(false) && realCanonicalInput != null) {
            JsonNode targetNode = rebound.get("target_position");
            JsonNode instancesNode = realCanonicalInput.path("instances");
            if (targetNode != null && targetNode.isTextual() && instancesNode.isArray()) {
                String strippedTarget = AiCacheFingerprints.stripIdsIfPositionString(targetNode.textValue());
                for (int i = 1; i < instancesNode.size(); i++) {
                    JsonNode ancPos = instancesNode.get(i).path("position");
                    if (ancPos.isTextual()
                            && AiCacheFingerprints.stripIdsIfPositionString(ancPos.textValue()).equals(strippedTarget)) {
                        rebound.put("target_position", ancPos.textValue());
                        break;
                    }
                }
            }
        }
        return rebound;
    }

    private static InstancePosition parseCompositeInstancePosition(
            JsonNode posNode,
            AiErrorCode errorCode,
            String label
    ) {
        if (posNode == null || !posNode.isTextual()) {
            throw new AiException(errorCode, label + " 必须是合法复合实例位置字符串");
        }
        final InstancePosition parsed;
        try {
            parsed = InstancePosition.parse(posNode.textValue());
        } catch (LexException | IllegalArgumentException ex) {
            throw new AiException(errorCode, label + " 实例位置词法不合法: " + posNode.textValue(), ex);
        }
        if (!parsed.path().isEmpty() && !parsed.path().get(parsed.path().size() - 1).hasId()) {
            throw new AiException(errorCode, label + " 必须是复合实例级位置（末段必须携带实例标识）: " + posNode.textValue());
        }
        return parsed;
    }

    private static boolean isStrictAncestorPosition(InstancePosition anc, InstancePosition child) {
        return anc.stage().equals(child.stage())
                && anc.root().equals(child.root())
                && anc.path().size() < child.path().size()
                && child.path().subList(0, anc.path().size()).equals(anc.path());
    }

    private static AiException invalidInput(String message) {
        return new AiException(AiErrorCode.FORMAT_VALUE_INVALID, message);
    }

    private static AiException invalidOutput(String message) {
        return new AiException(AiErrorCode.AI_OUTPUT_INVALID, message);
    }
}
