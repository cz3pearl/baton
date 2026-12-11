package me.mzj.baton.lang.capability;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 不可变的能力注册表容器（本身不依赖具体各层实现包，避免循环依赖）。
 */
public final class CapabilityRegistry {

    private final Map<String, RegisteredCapability> byName;
    private final List<RegisteredCapability> orderedList;
    private final List<CapabilityLayer> activeLayers;
    private final Map<CapabilityLayer, List<RegisteredCapability>> byLayer;
    private final List<String> registeredCaseGroups;

    private CapabilityRegistry(Map<String, RegisteredCapability> map) {
        this.byName = Collections.unmodifiableMap(new LinkedHashMap<>(map));
        this.orderedList = List.copyOf(map.values());

        Map<CapabilityLayer, List<RegisteredCapability>> grouped = new LinkedHashMap<>();
        for (CapabilityLayer layer : CapabilityLayer.values()) {
            List<RegisteredCapability> items = new ArrayList<>();
            for (RegisteredCapability cap : orderedList) {
                if (cap.layer() == layer) {
                    items.add(cap);
                }
            }
            if (!items.isEmpty()) {
                grouped.put(layer, List.copyOf(items));
            }
        }
        List<CapabilityLayer> layers = new ArrayList<>(grouped.keySet());
        layers.sort(Comparator.comparingInt(CapabilityLayer::number));
        this.activeLayers = List.copyOf(layers);
        this.byLayer = Collections.unmodifiableMap(grouped);

        Set<String> groups = new LinkedHashSet<>();
        for (RegisteredCapability cap : orderedList) {
            groups.addAll(cap.caseGroups());
        }
        this.registeredCaseGroups = List.copyOf(groups);
    }

    public static Builder builder() {
        return new Builder();
    }

    public List<RegisteredCapability> all() {
        return orderedList;
    }

    public Optional<RegisteredCapability> find(String name) {
        if (name == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(byName.get(name));
    }

    public RegisteredCapability getRequired(String name) {
        RegisteredCapability cap = name == null ? null : byName.get(name);
        if (cap == null) {
            throw new NoSuchElementException("未注册的能力: " + name);
        }
        return cap;
    }

    public List<CapabilityLayer> activeLayers() {
        return activeLayers;
    }

    public List<RegisteredCapability> byLayer(CapabilityLayer layer) {
        return byLayer.getOrDefault(layer, List.of());
    }

    public List<String> registeredCaseGroups() {
        return registeredCaseGroups;
    }

    public CallContext newCallContext() {
        return new CallContext(this);
    }

    public static final class Builder {
        private final Map<String, RegisteredCapability> map = new LinkedHashMap<>();

        private Builder() {
        }

        public Builder register(RegisteredCapability capability) {
            Objects.requireNonNull(capability, "capability");
            if (map.containsKey(capability.name())) {
                throw new IllegalArgumentException("重复注册的能力名: " + capability.name());
            }
            map.put(capability.name(), capability);
            return this;
        }

        public CapabilityRegistry build() {
            return new CapabilityRegistry(map);
        }
    }
}
