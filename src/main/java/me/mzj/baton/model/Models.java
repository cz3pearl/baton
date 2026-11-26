package me.mzj.baton.model;

import me.mzj.baton.util.Json;
import me.mzj.baton.util.Json.JsonSerializable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 人机协作编排核心领域模型（完全厂商中立，不耦合任何特定大模型或特定 Agent 平台）。
 */
public final class Models {

    private Models() {}

    public enum WorkflowMode {
        PLAN_THEN_EXECUTE,
        DIRECT_EXECUTE;

        public static WorkflowMode fromString(String raw, WorkflowMode fallback) {
            if (raw == null || raw.isBlank()) return fallback;
            try {
                return WorkflowMode.valueOf(raw.trim().toUpperCase());
            } catch (IllegalArgumentException e) {
                return fallback;
            }
        }
    }

    public enum TaskPhase {
        CREATED,
        PLANNING,
        WAITING_PLAN_APPROVAL,
        WAITING_CLARIFICATION,
        EXECUTING,
        COMPLETED,
        FAILED,
        CANCELLED;

        public boolean isTerminal() {
            return this == COMPLETED || this == FAILED || this == CANCELLED;
        }

        public boolean needsHuman() {
            return this == WAITING_PLAN_APPROVAL || this == WAITING_CLARIFICATION;
        }
    }

    public enum StepStatus {
        PENDING,
        RUNNING,
        WAITING_HUMAN,
        DONE,
        FAILED
    }

    public enum GateType {
        PLAN_APPROVAL,
        CLARIFICATION
    }

    public enum HumanAction {
        APPROVE,
        REVISE,
        ANSWER,
        CANCEL;

        public static HumanAction fromString(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("action is required");
            }
            return HumanAction.valueOf(raw.trim().toUpperCase());
        }
    }

    /**
     * 厂商中立的运行时配置：只保存当前选中的 providerId、通用模型档位以及按 providerId 隔离的参数字典。
     */
    public static final class RuntimeConfig implements JsonSerializable {
        public String activeProvider = "auto";
        public String defaultModel = "balanced";
        public Map<String, Map<String, String>> providerSettings = new LinkedHashMap<>();

        public static boolean isSecretKey(String key) {
            if (key == null) return false;
            String lower = key.toLowerCase(Locale.ROOT);
            return lower.contains("token") || lower.contains("key")
                    || lower.contains("secret") || lower.contains("password");
        }

        @Override
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("activeProvider", activeProvider);
            m.put("defaultModel", defaultModel);
            m.put("providerSettings", redactSettings(providerSettings, true));
            return m;
        }

        public Map<String, Object> toPersistedMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("activeProvider", activeProvider);
            m.put("defaultModel", defaultModel);
            // 持久化落盘时剔除所有敏感凭据（Token / API Key 仅驻留内存或从环境变量加载）
            m.put("providerSettings", redactSettings(providerSettings, false));
            return m;
        }

        private static Map<String, Object> redactSettings(
                Map<String, Map<String, String>> source,
                boolean maskPlaceholder
        ) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<String, Map<String, String>> pEntry : source.entrySet()) {
                Map<String, String> clean = new LinkedHashMap<>();
                for (Map.Entry<String, String> kv : pEntry.getValue().entrySet()) {
                    if (isSecretKey(kv.getKey())) {
                        if (maskPlaceholder && kv.getValue() != null && !kv.getValue().isBlank()) {
                            clean.put(kv.getKey(), "***");
                        }
                    } else {
                        clean.put(kv.getKey(), kv.getValue());
                    }
                }
                out.put(pEntry.getKey(), clean);
            }
            return out;
        }

        @SuppressWarnings("unchecked")
        public static RuntimeConfig fromMap(Map<String, Object> m) {
            RuntimeConfig cfg = new RuntimeConfig();
            if (m == null) return cfg;
            cfg.activeProvider = Json.str(m, "activeProvider", "auto");
            cfg.defaultModel = Json.str(m, "defaultModel", "balanced");
            Map<String, Object> rawSettings = Json.obj(m, "providerSettings");
            if (rawSettings != null) {
                for (Map.Entry<String, Object> entry : rawSettings.entrySet()) {
                    if (entry.getValue() instanceof Map<?, ?> sub) {
                        Map<String, String> kv = new LinkedHashMap<>();
                        for (Map.Entry<?, ?> se : sub.entrySet()) {
                            if (se.getValue() != null) {
                                kv.put(String.valueOf(se.getKey()), String.valueOf(se.getValue()));
                            }
                        }
                        cfg.providerSettings.put(entry.getKey(), kv);
                    }
                }
            }
            return cfg;
        }
    }

    public static final class InboxGate implements JsonSerializable {
        public String id;
        public GateType type;
        public String stageBeforeGate;
        public String title;
        public String prompt;
        public List<String> questions = new ArrayList<>();
        public List<String> options = new ArrayList<>();
        public String artifactPreview = "";
        public boolean resolved;
        public String humanAction = "";
        public String humanComment = "";
        public String createdAt = Instant.now().toString();
        public String resolvedAt = "";

        @Override
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("type", type != null ? type.name() : null);
            m.put("stageBeforeGate", stageBeforeGate);
            m.put("title", title);
            m.put("prompt", prompt);
            m.put("questions", questions);
            m.put("options", options);
            m.put("artifactPreview", artifactPreview);
            m.put("resolved", resolved);
            m.put("humanAction", humanAction);
            m.put("humanComment", humanComment);
            m.put("createdAt", createdAt);
            m.put("resolvedAt", resolvedAt);
            return m;
        }

        public static InboxGate fromMap(Map<String, Object> m) {
            if (m == null) return null;
            InboxGate g = new InboxGate();
            g.id = Json.str(m, "id", "");
            g.type = GateType.valueOf(Json.str(m, "type", "PLAN_APPROVAL"));
            g.stageBeforeGate = Json.str(m, "stageBeforeGate", "PLANNING");
            g.title = Json.str(m, "title", "");
            g.prompt = Json.str(m, "prompt", "");
            g.questions = Json.strList(m, "questions");
            g.options = Json.strList(m, "options");
            g.artifactPreview = Json.str(m, "artifactPreview", "");
            g.resolved = Json.bool(m, "resolved", false);
            g.humanAction = Json.str(m, "humanAction", "");
            g.humanComment = Json.str(m, "humanComment", "");
            g.createdAt = Json.str(m, "createdAt", "");
            g.resolvedAt = Json.str(m, "resolvedAt", "");
            return g;
        }
    }

    public static final class TaskStep implements JsonSerializable {
        public String id;
        public String phase;
        public String title;
        public StepStatus status = StepStatus.PENDING;
        public String providerId = "";
        public String providerName = "";
        public String sessionId = "";
        public String promptFile = "";
        public String resultFile = "";
        public String summary = "";
        public String startedAt = Instant.now().toString();
        public String completedAt = "";

        @Override
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("phase", phase);
            m.put("title", title);
            m.put("status", status.name());
            m.put("providerId", providerId);
            m.put("providerName", providerName);
            m.put("sessionId", sessionId);
            m.put("promptFile", promptFile);
            m.put("resultFile", resultFile);
            m.put("summary", summary);
            m.put("startedAt", startedAt);
            m.put("completedAt", completedAt);
            return m;
        }

        public static TaskStep fromMap(Map<String, Object> m) {
            TaskStep s = new TaskStep();
            s.id = Json.str(m, "id", "");
            s.phase = Json.str(m, "phase", "");
            s.title = Json.str(m, "title", "");
            s.status = StepStatus.valueOf(Json.str(m, "status", "PENDING"));
            s.providerId = Json.str(m, "providerId", "");
            s.providerName = Json.str(m, "providerName", "");
            s.sessionId = Json.str(m, "sessionId", "");
            s.promptFile = Json.str(m, "promptFile", "");
            s.resultFile = Json.str(m, "resultFile", "");
            s.summary = Json.str(m, "summary", "");
            s.startedAt = Json.str(m, "startedAt", "");
            s.completedAt = Json.str(m, "completedAt", "");
            return s;
        }
    }

    public static final class TaskEvent implements JsonSerializable {
        public String timestamp = Instant.now().toString();
        public String actor;
        public String type;
        public String detail;

        public TaskEvent() {}

        public TaskEvent(String actor, String type, String detail) {
            this.actor = actor;
            this.type = type;
            this.detail = detail;
        }

        @Override
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("timestamp", timestamp);
            m.put("actor", actor);
            m.put("type", type);
            m.put("detail", detail);
            return m;
        }

        public static TaskEvent fromMap(Map<String, Object> m) {
            TaskEvent e = new TaskEvent();
            e.timestamp = Json.str(m, "timestamp", "");
            e.actor = Json.str(m, "actor", "");
            e.type = Json.str(m, "type", "");
            e.detail = Json.str(m, "detail", "");
            return e;
        }
    }

    public static final class WorkflowTask implements JsonSerializable {
        public String id;
        public String title;
        public String goal;
        public WorkflowMode mode = WorkflowMode.PLAN_THEN_EXECUTE;
        public TaskPhase phase = TaskPhase.CREATED;
        public String model = "balanced";
        public String workspacePath = "";
        public String planMarkdown = "";
        public String finalDeliverable = "";
        public String errorMessage = "";
        public int revisionCount = 0;
        public List<String> humanNotes = new ArrayList<>();
        public InboxGate activeGate;
        public List<TaskStep> steps = new ArrayList<>();
        public List<TaskEvent> events = new ArrayList<>();
        public String createdAt = Instant.now().toString();
        public String updatedAt = Instant.now().toString();

        public void addEvent(String actor, String type, String detail) {
            events.add(new TaskEvent(actor, type, detail));
            updatedAt = Instant.now().toString();
        }

        @Override
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("title", title);
            m.put("goal", goal);
            m.put("mode", mode.name());
            m.put("phase", phase.name());
            m.put("model", model);
            m.put("workspacePath", workspacePath);
            m.put("planMarkdown", planMarkdown);
            m.put("finalDeliverable", finalDeliverable);
            m.put("errorMessage", errorMessage);
            m.put("revisionCount", revisionCount);
            m.put("humanNotes", humanNotes);
            m.put("activeGate", activeGate);
            m.put("steps", steps);
            m.put("events", events);
            m.put("createdAt", createdAt);
            m.put("updatedAt", updatedAt);
            return m;
        }

        @SuppressWarnings("unchecked")
        public static WorkflowTask fromMap(Map<String, Object> m) {
            WorkflowTask t = new WorkflowTask();
            t.id = Json.str(m, "id", "");
            t.title = Json.str(m, "title", "");
            t.goal = Json.str(m, "goal", "");
            t.mode = WorkflowMode.fromString(Json.str(m, "mode", "PLAN_THEN_EXECUTE"), WorkflowMode.PLAN_THEN_EXECUTE);
            t.phase = TaskPhase.valueOf(Json.str(m, "phase", "CREATED"));
            t.model = Json.str(m, "model", "balanced");
            t.workspacePath = Json.str(m, "workspacePath", "");
            t.planMarkdown = Json.str(m, "planMarkdown", "");
            t.finalDeliverable = Json.str(m, "finalDeliverable", "");
            t.errorMessage = Json.str(m, "errorMessage", "");
            t.revisionCount = Json.intVal(m, "revisionCount", 0);
            t.humanNotes = Json.strList(m, "humanNotes");
            t.activeGate = InboxGate.fromMap(Json.obj(m, "activeGate"));
            for (Object item : Json.arr(m, "steps")) {
                if (item instanceof Map<?, ?> stepMap) {
                    t.steps.add(TaskStep.fromMap((Map<String, Object>) stepMap));
                }
            }
            for (Object item : Json.arr(m, "events")) {
                if (item instanceof Map<?, ?> evMap) {
                    t.events.add(TaskEvent.fromMap((Map<String, Object>) evMap));
                }
            }
            t.createdAt = Json.str(m, "createdAt", "");
            t.updatedAt = Json.str(m, "updatedAt", "");
            return t;
        }
    }
}
