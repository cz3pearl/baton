package me.mzj.baton.progress;

import java.util.List;
import java.util.Objects;

/**
 * 单份通过 R1 校验的 baton-delivery/1 交付说明只读数据模型。
 */
public record DeliveryNote(
        String file,
        String format,
        String step,
        String summary,
        String mergedInto,
        List<String> caseGroups,
        List<Feature> features,
        List<String> notIncluded
) {
    public DeliveryNote {
        Objects.requireNonNull(file, "file");
        Objects.requireNonNull(format, "format");
        Objects.requireNonNull(step, "step");
        Objects.requireNonNull(summary, "summary");
        Objects.requireNonNull(caseGroups, "caseGroups");
        Objects.requireNonNull(features, "features");
        Objects.requireNonNull(notIncluded, "notIncluded");
        caseGroups = List.copyOf(caseGroups);
        features = List.copyOf(features);
        notIncluded = List.copyOf(notIncluded);
    }

    public enum FeatureKind {
        CAPABILITY,
        PAGE,
        API,
        DOCUMENT
    }

    public record PageLocation(String tab, String location) {
        public PageLocation {
            Objects.requireNonNull(tab, "tab");
            Objects.requireNonNull(location, "location");
        }
    }

    public sealed interface Tryout permits CapabilityTryout, PageTryout, ApiTryout {
    }

    public record CapabilityTryout(String caseId, String lookFor) implements Tryout {
        public CapabilityTryout {
            Objects.requireNonNull(caseId, "caseId");
            Objects.requireNonNull(lookFor, "lookFor");
        }
    }

    public record PageTryout(List<String> steps, String lookFor, String test) implements Tryout {
        public PageTryout {
            Objects.requireNonNull(steps, "steps");
            Objects.requireNonNull(lookFor, "lookFor");
            Objects.requireNonNull(test, "test");
            steps = List.copyOf(steps);
        }
    }

    public record ApiTryout(String test, String lookFor) implements Tryout {
        public ApiTryout {
            Objects.requireNonNull(test, "test");
            Objects.requireNonNull(lookFor, "lookFor");
        }
    }

    public record Feature(
            String id,
            FeatureKind kind,
            String title,
            String description,
            List<String> capabilities,
            PageLocation page,
            List<String> endpoints,
            List<String> files,
            List<Tryout> tryouts
    ) {
        public Feature {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(description, "description");
            Objects.requireNonNull(capabilities, "capabilities");
            Objects.requireNonNull(endpoints, "endpoints");
            Objects.requireNonNull(files, "files");
            Objects.requireNonNull(tryouts, "tryouts");
            capabilities = List.copyOf(capabilities);
            endpoints = List.copyOf(endpoints);
            files = List.copyOf(files);
            tryouts = List.copyOf(tryouts);
        }
    }
}
