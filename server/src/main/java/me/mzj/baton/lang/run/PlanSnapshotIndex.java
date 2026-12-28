package me.mzj.baton.lang.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.mzj.baton.lang.link.ExecutionPlanValidator;
import me.mzj.baton.lang.model.Quantity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 从已校验 {@code baton-plan/1} 快照提取的只读内存索引（供阶段 5 执行调度器与依赖解锁谓词高速随机查询）。
 */
public final class PlanSnapshotIndex {

    private final String entryType;
    private final Map<String, TypePlanEntry> typePlansByType;
    private final ObjectNode rawPlan;

    private PlanSnapshotIndex(
            String entryType,
            Map<String, TypePlanEntry> typePlansByType,
            ObjectNode rawPlan
    ) {
        this.entryType = Objects.requireNonNull(entryType, "entryType");
        this.typePlansByType = Collections.unmodifiableMap(new LinkedHashMap<>(typePlansByType));
        this.rawPlan = rawPlan.deepCopy();
    }

    /**
     * 从 {@code baton-plan/1} {@link ObjectNode} 构建只读索引（先经 {@link ExecutionPlanValidator#validate} 核对结构与规范键序）。
     */
    public static PlanSnapshotIndex fromPlan(ObjectNode planNode) {
        Objects.requireNonNull(planNode, "planNode");
        ObjectNode validated = ExecutionPlanValidator.validate(planNode, true);
        String entryType = validated.get("entry_type").textValue();

        Map<String, TypePlanEntry> tpMap = new LinkedHashMap<>();
        JsonNode typePlansArr = validated.get("type_plans");
        for (int i = 0; i < typePlansArr.size(); i++) {
            JsonNode tpNode = typePlansArr.get(i);
            String type = tpNode.get("type").textValue();
            String identifier = tpNode.get("identifier").textValue();
            int version = tpNode.get("version").intValue();
            String name = tpNode.get("name").textValue();

            JsonNode paramsArr = tpNode.get("params");
            List<ParamPlanEntry> params = new ArrayList<>(paramsArr.size());
            for (int pIdx = 0; pIdx < paramsArr.size(); pIdx++) {
                JsonNode pNode = paramsArr.get(pIdx);
                params.add(new ParamPlanEntry(
                        pNode.get("identifier").textValue(),
                        requireQuantity(pNode.get("quantity").textValue()),
                        pNode.get("type").textValue(),
                        pNode.get("passing_mode").textValue()
                ));
            }

            JsonNode foArr = tpNode.get("field_order");
            List<String> fieldOrder = new ArrayList<>(foArr.size());
            for (int fIdx = 0; fIdx < foArr.size(); fIdx++) {
                fieldOrder.add(foArr.get(fIdx).textValue());
            }

            JsonNode fieldsArr = tpNode.get("fields");
            List<FieldPlanEntry> fields = new ArrayList<>(fieldsArr.size());
            for (int fIdx = 0; fIdx < fieldsArr.size(); fIdx++) {
                JsonNode fNode = fieldsArr.get(fIdx);
                fields.add(new FieldPlanEntry(
                        fNode.get("identifier").textValue(),
                        requireQuantity(fNode.get("quantity").textValue()),
                        fNode.get("category").textValue(),
                        fNode.get("value_kind").textValue(),
                        fNode.get("target").textValue(),
                        optionalText(fNode, "dynamic_source"),
                        optionalText(fNode, "fill_mode")
                ));
            }

            JsonNode checksArr = tpNode.get("checks");
            List<CheckPlanEntry> checks = new ArrayList<>(checksArr.size());
            for (int cIdx = 0; cIdx < checksArr.size(); cIdx++) {
                JsonNode cNode = checksArr.get(cIdx);
                JsonNode ufArr = cNode.get("used_fields");
                List<String> usedFields = List.of();
                if (ufArr != null && ufArr.isArray()) {
                    List<String> ufList = new ArrayList<>(ufArr.size());
                    for (int uIdx = 0; uIdx < ufArr.size(); uIdx++) {
                        ufList.add(ufArr.get(uIdx).textValue());
                    }
                    usedFields = List.copyOf(ufList);
                }
                JsonNode whenNode = cNode.get("when");
                CheckWhenEntry whenEntry = new CheckWhenEntry(
                        whenNode.get("trigger").textValue(),
                        optionalText(whenNode, "after_field"),
                        optionalText(whenNode, "condition")
                );
                checks.add(new CheckPlanEntry(
                        cNode.get("at").textValue(),
                        cNode.get("kind").textValue(),
                        optionalText(cNode, "field"),
                        cNode.get("scope").textValue(),
                        cNode.get("form").textValue(),
                        cNode.get("judge").textValue(),
                        usedFields,
                        whenEntry
                ));
            }

            JsonNode depsArr = tpNode.get("dependencies");
            List<DependencyEdge> dependencies = new ArrayList<>(depsArr.size());
            for (int dIdx = 0; dIdx < depsArr.size(); dIdx++) {
                JsonNode dNode = depsArr.get(dIdx);
                JsonNode fpArr = dNode.get("from_path");
                List<String> fromPath = new ArrayList<>(fpArr.size());
                for (int sIdx = 0; sIdx < fpArr.size(); sIdx++) {
                    fromPath.add(fpArr.get(sIdx).textValue());
                }
                dependencies.add(new DependencyEdge(
                        dNode.get("kind").textValue(),
                        dNode.get("from_kind").textValue(),
                        optionalText(dNode, "from_field"),
                        optionalText(dNode, "from_param"),
                        fromPath,
                        dNode.get("to_field").textValue(),
                        optionalText(dNode, "to_param"),
                        optionalText(dNode, "defined_at")
                ));
            }

            tpMap.put(type, new TypePlanEntry(
                    type,
                    identifier,
                    version,
                    name,
                    params,
                    fieldOrder,
                    fields,
                    checks,
                    dependencies
            ));
        }

        return new PlanSnapshotIndex(entryType, tpMap, validated);
    }

    public String entryType() {
        return entryType;
    }

    public Map<String, TypePlanEntry> typePlansByType() {
        return typePlansByType;
    }

    public TypePlanEntry typePlan(String type) {
        return typePlansByType.get(type);
    }

    public ObjectNode rawPlan() {
        return rawPlan.deepCopy();
    }

    private static Quantity requireQuantity(String label) {
        return Quantity.fromLabel(label)
                .orElseThrow(() -> new IllegalArgumentException("未知的 Quantity 取值: " + label));
    }

    private static String optionalText(JsonNode obj, String key) {
        JsonNode child = obj.get(key);
        return child == null || child.isNull() ? null : child.textValue();
    }

    /**
     * 单个静态类型版本的执行计划索引条目。
     */
    public static final class TypePlanEntry {
        private final String type;
        private final String identifier;
        private final int version;
        private final String name;
        private final List<ParamPlanEntry> params;
        private final Map<String, ParamPlanEntry> paramsByIdentifier;
        private final List<String> fieldOrder;
        private final List<FieldPlanEntry> fields;
        private final Map<String, FieldPlanEntry> fieldsByIdentifier;
        private final List<CheckPlanEntry> checks;
        private final Map<String, List<CheckPlanEntry>> fieldChecksByField;
        private final List<CheckPlanEntry> typeChecks;
        private final List<DependencyEdge> dependencies;
        private final Map<String, List<DependencyEdge>> dependenciesByToField;

        public TypePlanEntry(
                String type,
                String identifier,
                int version,
                String name,
                List<ParamPlanEntry> params,
                List<String> fieldOrder,
                List<FieldPlanEntry> fields,
                List<DependencyEdge> dependencies
        ) {
            this(type, identifier, version, name, params, fieldOrder, fields, List.of(), dependencies);
        }

        public TypePlanEntry(
                String type,
                String identifier,
                int version,
                String name,
                List<ParamPlanEntry> params,
                List<String> fieldOrder,
                List<FieldPlanEntry> fields,
                List<CheckPlanEntry> checks,
                List<DependencyEdge> dependencies
        ) {
            this.type = Objects.requireNonNull(type, "type");
            this.identifier = Objects.requireNonNull(identifier, "identifier");
            this.version = version;
            this.name = Objects.requireNonNull(name, "name");
            this.params = List.copyOf(Objects.requireNonNull(params, "params"));
            this.fieldOrder = List.copyOf(Objects.requireNonNull(fieldOrder, "fieldOrder"));
            this.fields = List.copyOf(Objects.requireNonNull(fields, "fields"));
            this.checks = List.copyOf(Objects.requireNonNull(checks, "checks"));
            this.dependencies = List.copyOf(Objects.requireNonNull(dependencies, "dependencies"));

            Map<String, ParamPlanEntry> pMap = new LinkedHashMap<>(this.params.size());
            for (ParamPlanEntry p : this.params) {
                pMap.put(p.identifier(), p);
            }
            this.paramsByIdentifier = Collections.unmodifiableMap(pMap);

            Map<String, FieldPlanEntry> fMap = new LinkedHashMap<>(this.fields.size());
            for (FieldPlanEntry f : this.fields) {
                fMap.put(f.identifier(), f);
            }
            this.fieldsByIdentifier = Collections.unmodifiableMap(fMap);

            Map<String, List<CheckPlanEntry>> fcMutable = new LinkedHashMap<>();
            List<CheckPlanEntry> tcMutable = new ArrayList<>();
            for (CheckPlanEntry ck : this.checks) {
                if ("字段校验".equals(ck.kind()) && ck.field() != null) {
                    fcMutable.computeIfAbsent(ck.field(), k -> new ArrayList<>()).add(ck);
                } else if ("类型校验".equals(ck.kind())) {
                    tcMutable.add(ck);
                }
            }
            Map<String, List<CheckPlanEntry>> fcImm = new LinkedHashMap<>(fcMutable.size());
            for (Map.Entry<String, List<CheckPlanEntry>> e : fcMutable.entrySet()) {
                fcImm.put(e.getKey(), List.copyOf(e.getValue()));
            }
            this.fieldChecksByField = Collections.unmodifiableMap(fcImm);
            this.typeChecks = List.copyOf(tcMutable);

            Map<String, List<DependencyEdge>> dMutable = new LinkedHashMap<>();
            for (DependencyEdge dep : this.dependencies) {
                dMutable.computeIfAbsent(dep.toField(), k -> new ArrayList<>()).add(dep);
            }
            Map<String, List<DependencyEdge>> dImm = new LinkedHashMap<>(dMutable.size());
            for (Map.Entry<String, List<DependencyEdge>> e : dMutable.entrySet()) {
                dImm.put(e.getKey(), List.copyOf(e.getValue()));
            }
            this.dependenciesByToField = Collections.unmodifiableMap(dImm);
        }

        public String type() {
            return type;
        }

        public String identifier() {
            return identifier;
        }

        public int version() {
            return version;
        }

        public String name() {
            return name;
        }

        public List<ParamPlanEntry> params() {
            return params;
        }

        public ParamPlanEntry param(String paramIdent) {
            return paramsByIdentifier.get(paramIdent);
        }

        public List<String> fieldOrder() {
            return fieldOrder;
        }

        public List<FieldPlanEntry> fields() {
            return fields;
        }

        public FieldPlanEntry field(String fieldIdent) {
            return fieldsByIdentifier.get(fieldIdent);
        }

        public List<CheckPlanEntry> checks() {
            return checks;
        }

        public List<CheckPlanEntry> fieldChecks(String fieldIdent) {
            return fieldChecksByField.getOrDefault(fieldIdent, List.of());
        }

        public List<CheckPlanEntry> typeChecks() {
            return typeChecks;
        }

        public List<DependencyEdge> dependencies() {
            return dependencies;
        }

        public List<DependencyEdge> dependenciesToField(String toField) {
            return dependenciesByToField.getOrDefault(toField, List.of());
        }
    }

    /**
     * 校验安排条目（对应 {@code baton-plan/1} 的 {@code type_plans[*].checks[*]}）。
     */
    public record CheckPlanEntry(
            String at,
            String kind,
            String field,
            String scope,
            String form,
            String judge,
            List<String> usedFields,
            CheckWhenEntry when
    ) {
        public CheckPlanEntry {
            Objects.requireNonNull(at, "at");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(scope, "scope");
            Objects.requireNonNull(form, "form");
            Objects.requireNonNull(judge, "judge");
            usedFields = usedFields == null ? List.of() : List.copyOf(usedFields);
            Objects.requireNonNull(when, "when");
        }
    }

    /**
     * 校验判定时机安排条目（对应 {@code baton-plan/1} 的 {@code type_plans[*].checks[*].when}）。
     */
    public record CheckWhenEntry(
            String trigger,
            String afterField,
            String condition
    ) {
        public CheckWhenEntry {
            Objects.requireNonNull(trigger, "trigger");
        }
    }

    /**
     * 依据参数传递方式安排条目。
     */
    public record ParamPlanEntry(
            String identifier,
            Quantity quantity,
            String type,
            String passingMode
    ) {
        public ParamPlanEntry {
            Objects.requireNonNull(identifier, "identifier");
            Objects.requireNonNull(quantity, "quantity");
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(passingMode, "passingMode");
        }
    }

    /**
     * 字段分类、目标与填写方式安排条目。
     */
    public record FieldPlanEntry(
            String identifier,
            Quantity quantity,
            String category,
            String valueKind,
            String target,
            String dynamicSource,
            String fillMode
    ) {
        public FieldPlanEntry {
            Objects.requireNonNull(identifier, "identifier");
            Objects.requireNonNull(quantity, "quantity");
            Objects.requireNonNull(category, "category");
            Objects.requireNonNull(valueKind, "valueKind");
            Objects.requireNonNull(target, "target");
        }
    }

    /**
     * 字段间三类依赖边（{@code "动态类型"}、{@code "引用"}、{@code "传参"}）。
     */
    public record DependencyEdge(
            String kind,
            String fromKind,
            String fromField,
            String fromParam,
            List<String> fromPath,
            String toField,
            String toParam,
            String definedAt
    ) {
        public DependencyEdge {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(fromKind, "fromKind");
            fromPath = List.copyOf(Objects.requireNonNull(fromPath, "fromPath"));
            Objects.requireNonNull(toField, "toField");
        }
    }
}
