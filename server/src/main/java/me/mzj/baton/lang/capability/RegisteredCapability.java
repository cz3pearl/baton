package me.mzj.baton.lang.capability;

import java.util.List;
import java.util.Objects;

/**
 * 单个已注册能力的完整元数据与运行行为。
 */
public record RegisteredCapability(
        CapabilityLayer layer,
        String name,
        String title,
        InputFormat inputFormat,
        String outputDescription,
        List<String> caseGroups,
        CapabilityHandler handler,
        RoundtripCheck roundtrip,
        ExpectationResolver expectationResolver,
        TrialDiagnosticsProvider diagnosticsProvider,
        PostStateVerifier postStateVerifier
) {
    public RegisteredCapability(
            CapabilityLayer layer,
            String name,
            String title,
            InputFormat inputFormat,
            String outputDescription,
            List<String> caseGroups,
            CapabilityHandler handler,
            RoundtripCheck roundtrip,
            ExpectationResolver expectationResolver,
            TrialDiagnosticsProvider diagnosticsProvider
    ) {
        this(layer, name, title, inputFormat, outputDescription, caseGroups, handler, roundtrip,
                expectationResolver, diagnosticsProvider, null);
    }

    public RegisteredCapability(
            CapabilityLayer layer,
            String name,
            String title,
            InputFormat inputFormat,
            String outputDescription,
            List<String> caseGroups,
            CapabilityHandler handler,
            RoundtripCheck roundtrip
    ) {
        this(layer, name, title, inputFormat, outputDescription, caseGroups, handler, roundtrip, null, null);
    }

    public RegisteredCapability(
            CapabilityLayer layer,
            String name,
            String title,
            InputFormat inputFormat,
            String outputDescription,
            List<String> caseGroups,
            CapabilityHandler handler,
            RoundtripCheck roundtrip,
            ExpectationResolver expectationResolver
    ) {
        this(
                layer,
                name,
                title,
                inputFormat,
                outputDescription,
                caseGroups,
                handler,
                roundtrip,
                expectationResolver,
                null
        );
    }

    public RegisteredCapability {
        Objects.requireNonNull(layer, "layer");
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("能力名不能为空");
        }
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("能力中文名称不能为空: " + name);
        }
        Objects.requireNonNull(inputFormat, "inputFormat");
        if (outputDescription == null || outputDescription.isBlank()) {
            throw new IllegalArgumentException("能力输出说明不能为空: " + name);
        }
        if (caseGroups == null || caseGroups.isEmpty()) {
            throw new IllegalArgumentException("能力关联的用例组不能为空: " + name);
        }
        for (String group : caseGroups) {
            if (group == null || group.isBlank()) {
                throw new IllegalArgumentException("能力关联的用例组名称不能为空: " + name);
            }
        }
        caseGroups = List.copyOf(caseGroups);
        Objects.requireNonNull(handler, "handler");
    }
}
