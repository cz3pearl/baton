package me.mzj.baton.progress;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 组合 R1–R8 与测试期追加规则 T2–T4 的全量交付说明核对器。
 */
public final class DeliveryRepositoryVerifier {

    private DeliveryRepositoryVerifier() {
    }

    public static List<ProgressIssue> verifyWithExplicitControllers(
            Path repoRoot,
            Set<String> registeredCapabilities,
            Collection<Class<?>> controllerClasses,
            ClassLoader classLoader
    ) {
        Objects.requireNonNull(repoRoot, "repoRoot");
        Objects.requireNonNull(registeredCapabilities, "registeredCapabilities");
        Objects.requireNonNull(controllerClasses, "controllerClasses");
        Objects.requireNonNull(classLoader, "classLoader");
        return verifyInternal(
                repoRoot,
                registeredCapabilities,
                classLoader,
                () -> new SpringEndpointExtractor.EndpointScanResult.Ok(
                        SpringEndpointExtractor.extractFromControllerClasses(controllerClasses)
                )
        );
    }

    public static List<ProgressIssue> verifyWithProductClassesDir(
            Path repoRoot,
            Set<String> registeredCapabilities,
            ClassLoader classLoader
    ) {
        Objects.requireNonNull(repoRoot, "repoRoot");
        Objects.requireNonNull(registeredCapabilities, "registeredCapabilities");
        Objects.requireNonNull(classLoader, "classLoader");
        return verifyInternal(
                repoRoot,
                registeredCapabilities,
                classLoader,
                () -> SpringEndpointExtractor.scanProductControllers(
                        repoRoot.resolve("server/target/classes"),
                        classLoader
                )
        );
    }

    private static List<ProgressIssue> verifyInternal(
            Path repoRoot,
            Set<String> registeredCapabilities,
            ClassLoader classLoader,
            Supplier<SpringEndpointExtractor.EndpointScanResult> endpointScanSupplier
    ) {
        DeliveryChecker.CheckReport rReport = DeliveryChecker.check(repoRoot, registeredCapabilities);

        // docs/delivery/ 不存在或不是目录时，只返回该单条 R1，不再执行 T2–T4
        Path deliveryDir = repoRoot.resolve("docs/delivery");
        if (!Files.exists(deliveryDir, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(deliveryDir)
                || !Files.isDirectory(deliveryDir, LinkOption.NOFOLLOW_LINKS)) {
            return rReport.issues();
        }

        List<ProgressIssue> issues = new ArrayList<>(rReport.issues());
        Map<String, DeliveryNote> validNotes = rReport.validNotesByStep();

        // T2：web/index.html 顶栏 data-tab 提取与页面类功能 page.tab 比对
        TopbarTabExtractor.ExtractResult tabResult = TopbarTabExtractor.extract(repoRoot);
        if (tabResult instanceof TopbarTabExtractor.ExtractResult.Failed failed) {
            issues.add(failed.issue());
        } else if (tabResult instanceof TopbarTabExtractor.ExtractResult.Ok ok) {
            Set<String> validTabs = ok.tabs();
            for (DeliveryNote note : validNotes.values()) {
                for (DeliveryNote.Feature feature : note.features()) {
                    if (feature.kind() == DeliveryNote.FeatureKind.PAGE) {
                        String tab = feature.page().tab();
                        if (!validTabs.contains(tab)) {
                            issues.add(new ProgressIssue(
                                    note.file(),
                                    "T2",
                                    "功能 " + feature.id() + " 的 page.tab \"" + tab
                                            + "\" 不在 web/index.html 顶栏 data-tab 中"
                            ));
                        }
                    }
                }
            }
        }

        // T3：页面类与接口类试验的测试方法存在性及页面类 ui-smoke 标签检查
        for (DeliveryNote note : validNotes.values()) {
            for (DeliveryNote.Feature feature : note.features()) {
                if (feature.kind() == DeliveryNote.FeatureKind.PAGE) {
                    for (DeliveryNote.Tryout tryout : feature.tryouts()) {
                        DeliveryNote.PageTryout pageTryout = (DeliveryNote.PageTryout) tryout;
                        TestMethodInspector.verifyTestReference(
                                note.file(), feature.id(), pageTryout.test(), true, classLoader
                        ).ifPresent(issues::add);
                    }
                } else if (feature.kind() == DeliveryNote.FeatureKind.API) {
                    for (DeliveryNote.Tryout tryout : feature.tryouts()) {
                        DeliveryNote.ApiTryout apiTryout = (DeliveryNote.ApiTryout) tryout;
                        TestMethodInspector.verifyTestReference(
                                note.file(), feature.id(), apiTryout.test(), false, classLoader
                        ).ifPresent(issues::add);
                    }
                }
            }
        }

        // T4：服务端请求映射提取与接口类功能 endpoints 原样精确比对（① 失败时跳过 ②）
        SpringEndpointExtractor.EndpointScanResult endpointResult = endpointScanSupplier.get();
        if (endpointResult instanceof SpringEndpointExtractor.EndpointScanResult.Failed failed) {
            issues.add(failed.issue());
        } else if (endpointResult instanceof SpringEndpointExtractor.EndpointScanResult.Ok ok) {
            Set<String> endpoints = ok.endpoints();
            for (DeliveryNote note : validNotes.values()) {
                for (DeliveryNote.Feature feature : note.features()) {
                    if (feature.kind() == DeliveryNote.FeatureKind.API) {
                        for (String declaredEndpoint : feature.endpoints()) {
                            if (!endpoints.contains(declaredEndpoint)) {
                                issues.add(new ProgressIssue(
                                        note.file(),
                                        "T4",
                                        "功能 " + feature.id() + " 声明的接口在服务端请求映射中未找到："
                                                + declaredEndpoint
                                ));
                            }
                        }
                    }
                }
            }
        }

        issues.sort(ProgressIssue.COMPARATOR);
        return List.copyOf(issues);
    }
}
