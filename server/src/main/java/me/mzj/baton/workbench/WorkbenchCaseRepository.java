package me.mzj.baton.workbench;

import me.mzj.baton.lang.capability.CapabilityLayer;
import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.capability.RegisteredCapability;
import me.mzj.baton.lang.cases.CaseFileReader;
import me.mzj.baton.lang.cases.CaseGroupFile;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;

/**
 * 验证台用例文件读取器：每次请求从配置的目录直接读取一次，同一请求内复用本次快照，不做跨请求缓存。
 * 目录或已注册用例文件找不到、解析失败或跨文件编号重复时明确抛 {@link CaseRepositoryException}。
 */
@Component
public class WorkbenchCaseRepository {

    public static final String ROOT_NODE_ID = "root";
    public static final String LAYER_PREFIX = "layer:";
    public static final String CAP_PREFIX = "cap:";
    public static final String GROUP_PREFIX = "group:";

    private final BatonWorkbenchProperties properties;
    private final CapabilityRegistry registry;

    public WorkbenchCaseRepository(BatonWorkbenchProperties properties, CapabilityRegistry registry) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.registry = Objects.requireNonNull(registry, "registry");
    }

    public LoadedCaseSnapshot loadSnapshot() {
        Path dir = resolveCasesDirectory();
        List<LocatedCase> allCases = new ArrayList<>();
        Map<String, LocatedCase> byId = new LinkedHashMap<>();
        Map<String, String> groupByCaseId = new LinkedHashMap<>();
        Map<String, Map<String, CaseGroupFile.CaseItem>> casesByGroup = new LinkedHashMap<>();
        Map<String, List<LocatedCase>> locatedCasesByGroup = new LinkedHashMap<>();
        Map<String, String> groupTitlesByGroup = new LinkedHashMap<>();

        for (String groupName : registry.registeredCaseGroups()) {
            Path file = dir.resolve(groupName + ".json");
            if (!Files.isRegularFile(file)) {
                throw new CaseRepositoryException("找不到已注册用例组文件: " + file);
            }
            CaseGroupFile groupFile;
            try {
                groupFile = CaseFileReader.read(file);
            } catch (IOException | RuntimeException ex) {
                throw new CaseRepositoryException("读取用例文件失败: " + file + " — " + ex.getMessage(), ex);
            }
            if (!groupName.equals(groupFile.group())) {
                throw new CaseRepositoryException(
                        "用例文件 group 字段与文件名不一致: 文件 " + file + " 期望 " + groupName + "，实际 " + groupFile.group()
                );
            }
            Map<String, CaseGroupFile.CaseItem> singleGroupMap = new LinkedHashMap<>();
            List<LocatedCase> singleGroupCases = new ArrayList<>();
            for (CaseGroupFile.CaseItem item : groupFile.cases()) {
                String prevGroup = groupByCaseId.put(item.id(), groupName);
                if (prevGroup != null) {
                    throw new CaseRepositoryException(
                            "用例编号重复: " + item.id() + "（同时出现在 " + prevGroup + " 与 " + groupName + "）"
                    );
                }
                LocatedCase located = new LocatedCase(groupName, item);
                allCases.add(located);
                byId.put(item.id(), located);
                singleGroupMap.put(item.id(), item);
                singleGroupCases.add(located);
            }
            casesByGroup.put(groupName, Collections.unmodifiableMap(singleGroupMap));
            locatedCasesByGroup.put(groupName, List.copyOf(singleGroupCases));
            String rawTitle = groupFile.title();
            groupTitlesByGroup.put(groupName, (rawTitle == null || rawTitle.isBlank()) ? "" : rawTitle);
        }
        return new LoadedCaseSnapshot(
                dir,
                allCases,
                byId,
                casesByGroup,
                locatedCasesByGroup,
                groupTitlesByGroup,
                registry
        );
    }

    public Path resolveCasesDirectory() {
        String configured = properties.getCasesDir();
        if (configured == null || configured.isBlank()) {
            throw new CaseRepositoryException("未配置验证台用例目录（配置项 baton.workbench.cases-dir 为空）");
        }
        List<Path> attempted = new ArrayList<>();
        for (String part : configured.split(",")) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            Path candidate = Path.of(trimmed).toAbsolutePath().normalize();
            attempted.add(candidate);
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
        }
        throw new CaseRepositoryException(
                "找不到验证台用例目录（配置项 baton.workbench.cases-dir，已尝试路径: " + attempted + "）"
        );
    }

    public record LocatedCase(String group, CaseGroupFile.CaseItem item) {
    }

    public static final class LoadedCaseSnapshot {
        private final Path directory;
        private final List<LocatedCase> allCases;
        private final Map<String, LocatedCase> byId;
        private final Map<String, Map<String, CaseGroupFile.CaseItem>> casesByGroup;
        private final Map<String, List<LocatedCase>> locatedCasesByGroup;
        private final Map<String, String> groupTitlesByGroup;
        private final CapabilityRegistry registry;

        private LoadedCaseSnapshot(
                Path directory,
                List<LocatedCase> allCases,
                Map<String, LocatedCase> byId,
                Map<String, Map<String, CaseGroupFile.CaseItem>> casesByGroup,
                Map<String, List<LocatedCase>> locatedCasesByGroup,
                Map<String, String> groupTitlesByGroup,
                CapabilityRegistry registry
        ) {
            this.directory = directory;
            this.allCases = List.copyOf(allCases);
            this.byId = Collections.unmodifiableMap(new LinkedHashMap<>(byId));
            this.casesByGroup = Collections.unmodifiableMap(new LinkedHashMap<>(casesByGroup));
            this.locatedCasesByGroup = Collections.unmodifiableMap(new LinkedHashMap<>(locatedCasesByGroup));
            this.groupTitlesByGroup = Collections.unmodifiableMap(new LinkedHashMap<>(groupTitlesByGroup));
            this.registry = registry;
        }

        public Map<String, CaseGroupFile.CaseItem> groupCasesById(String groupName) {
            return casesByGroup.getOrDefault(groupName, Map.of());
        }

        public Path directory() {
            return directory;
        }

        public List<LocatedCase> allCases() {
            return allCases;
        }

        public Optional<LocatedCase> findCase(String caseId) {
            if (caseId == null) {
                return Optional.empty();
            }
            return Optional.ofNullable(byId.get(caseId));
        }

        public List<LocatedCase> casesForCapability(RegisteredCapability cap) {
            List<LocatedCase> out = new ArrayList<>();
            for (LocatedCase lc : allCases) {
                if (cap.name().equals(lc.item().capability())) {
                    out.add(lc);
                }
            }
            return out;
        }

        public List<LocatedCase> casesForLayer(CapabilityLayer layer) {
            List<RegisteredCapability> layerCaps = registry.byLayer(layer);
            List<LocatedCase> out = new ArrayList<>();
            for (LocatedCase lc : allCases) {
                for (RegisteredCapability cap : layerCaps) {
                    if (cap.name().equals(lc.item().capability())) {
                        out.add(lc);
                        break;
                    }
                }
            }
            return out;
        }

        public List<LocatedCase> casesForNode(String nodeId) {
            if (ROOT_NODE_ID.equals(nodeId)) {
                // 根节点包含已注册用例组文件内的全部用例（含尚未注册能力的用例，运行时按“未实现的能力”判失败）
                return allCases;
            }
            if (nodeId != null && nodeId.startsWith(LAYER_PREFIX)) {
                String key = nodeId.substring(LAYER_PREFIX.length());
                CapabilityLayer layer = CapabilityLayer.fromKey(key)
                        .filter(l -> registry.activeLayers().contains(l))
                        .orElseThrow(() -> new NoSuchElementException("不存在的层节点: " + nodeId));
                return casesForLayer(layer);
            }
            if (nodeId != null && nodeId.startsWith(CAP_PREFIX)) {
                String capName = nodeId.substring(CAP_PREFIX.length());
                RegisteredCapability cap = registry.getRequired(capName);
                return casesForCapability(cap);
            }
            if (nodeId != null && nodeId.startsWith(GROUP_PREFIX)) {
                String groupName = nodeId.substring(GROUP_PREFIX.length());
                List<LocatedCase> groupCases = locatedCasesByGroup.get(groupName);
                if (groupCases == null) {
                    throw new NoSuchElementException("不存在的用例组节点: " + nodeId);
                }
                return groupCases;
            }
            throw new NoSuchElementException("不存在的能力树节点: " + nodeId);
        }

        public String titleForNode(String nodeId) {
            if (ROOT_NODE_ID.equals(nodeId)) {
                return "全部已注册能力";
            }
            if (nodeId != null && nodeId.startsWith(LAYER_PREFIX)) {
                String key = nodeId.substring(LAYER_PREFIX.length());
                CapabilityLayer layer = CapabilityLayer.fromKey(key)
                        .filter(l -> registry.activeLayers().contains(l))
                        .orElseThrow(() -> new NoSuchElementException("不存在的层节点: " + nodeId));
                return layer.displayLabel();
            }
            if (nodeId != null && nodeId.startsWith(CAP_PREFIX)) {
                String capName = nodeId.substring(CAP_PREFIX.length());
                RegisteredCapability cap = registry.getRequired(capName);
                return cap.title() + " (" + cap.name() + ")";
            }
            if (nodeId != null && nodeId.startsWith(GROUP_PREFIX)) {
                String groupName = nodeId.substring(GROUP_PREFIX.length());
                if (!locatedCasesByGroup.containsKey(groupName)) {
                    throw new NoSuchElementException("不存在的用例组节点: " + nodeId);
                }
                String rawTitle = groupTitlesByGroup.getOrDefault(groupName, "");
                return rawTitle.isBlank() ? groupName : (rawTitle + " (" + groupName + ")");
            }
            throw new NoSuchElementException("不存在的能力树节点: " + nodeId);
        }
    }
}
