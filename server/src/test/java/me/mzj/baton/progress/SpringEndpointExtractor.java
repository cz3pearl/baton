package me.mzj.baton.progress;

import me.mzj.baton.BatonApplication;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.lang.reflect.Method;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * T4 服务端请求映射提取器：只扫描产品编译目录 target/classes，按白名单与原样路径拼接提取显式 HTTP 端点。
 */
public final class SpringEndpointExtractor {

    private static final String PRODUCT_CLASSES_REL = "server/target/classes/";
    private static final String CLASS_SUFFIX = ".class";

    private SpringEndpointExtractor() {
    }

    public sealed interface EndpointScanResult
            permits EndpointScanResult.Ok, EndpointScanResult.Failed {
        record Ok(Set<String> endpoints) implements EndpointScanResult {
            public Ok {
                Objects.requireNonNull(endpoints, "endpoints");
                endpoints = Collections.unmodifiableSet(new LinkedHashSet<>(endpoints));
            }
        }

        record Failed(ProgressIssue issue) implements EndpointScanResult {
            public Failed {
                Objects.requireNonNull(issue, "issue");
            }
        }
    }

    public static Path locateProductClassesDir() {
        CodeSource codeSource = BatonApplication.class.getProtectionDomain().getCodeSource();
        if (codeSource == null) {
            throw new IllegalStateException("无法获取 BatonApplication 的 CodeSource");
        }
        URL location = codeSource.getLocation();
        if (location == null) {
            throw new IllegalStateException("无法获取 BatonApplication 的编译目录 URL");
        }
        Path dir;
        try {
            dir = Path.of(location.toURI());
        } catch (URISyntaxException | IllegalArgumentException ex) {
            throw new IllegalStateException("无法解析产品编译目录 URI: " + location, ex);
        }
        for (Path segment : dir) {
            if ("test-classes".equals(segment.toString())) {
                throw new IllegalStateException("产品编译目录不得指向 test-classes: " + dir);
            }
        }
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(dir)
                || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("产品编译目录不存在或不是真实目录: " + dir);
        }
        return dir;
    }

    public static EndpointScanResult scanProductControllers() {
        Path classesDir;
        try {
            classesDir = locateProductClassesDir();
        } catch (RuntimeException ex) {
            return failScan("定位产品编译目录失败：" + ex.getMessage());
        }
        ClassLoader loader = BatonApplication.class.getClassLoader();
        if (loader == null) {
            loader = Thread.currentThread().getContextClassLoader();
        }
        return scanProductControllers(classesDir, loader);
    }

    public static EndpointScanResult scanProductControllers(Path classesDir, ClassLoader classLoader) {
        Objects.requireNonNull(classesDir, "classesDir");
        Objects.requireNonNull(classLoader, "classLoader");

        if (!Files.exists(classesDir, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(classesDir)
                || !Files.isDirectory(classesDir, LinkOption.NOFOLLOW_LINKS)) {
            return failScan("目录不存在或不是目录");
        }

        List<Path> classFiles = new ArrayList<>();
        boolean[] sawSymlink = new boolean[]{false};
        try {
            Files.walkFileTree(classesDir, Set.of(), Integer.MAX_VALUE, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (attrs.isSymbolicLink() || Files.isSymbolicLink(dir)) {
                        sawSymlink[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isSymbolicLink() || Files.isSymbolicLink(file)) {
                        sawSymlink[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    if (attrs.isRegularFile()) {
                        String fileName = file.getFileName().toString();
                        if (fileName.endsWith(CLASS_SUFFIX)
                                && !"module-info.class".equals(fileName)
                                && !"package-info.class".equals(fileName)) {
                            classFiles.add(file);
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ex) {
            return failScan("扫描目录失败：" + ex.getMessage());
        }

        if (sawSymlink[0]) {
            return failScan("产品编译目录内包含不允许的符号链接");
        }

        classFiles.sort(Comparator.comparing(p -> classesDir.relativize(p).toString()));

        List<Class<?>> controllerClasses = new ArrayList<>();
        for (Path classFile : classFiles) {
            String binaryName = toBinaryClassName(classesDir.relativize(classFile));
            Class<?> clazz;
            try {
                clazz = Class.forName(binaryName, false, classLoader);
            } catch (ClassNotFoundException | LinkageError ex) {
                return failScan("无法加载类 " + binaryName + "：" + ex.getMessage());
            }
            if (isProductController(clazz)) {
                controllerClasses.add(clazz);
            }
        }

        return new EndpointScanResult.Ok(extractFromControllerClasses(controllerClasses));
    }

    public static Set<String> extractFromControllerClasses(Collection<Class<?>> controllerClasses) {
        Objects.requireNonNull(controllerClasses, "controllerClasses");
        Set<String> endpoints = new LinkedHashSet<>();

        for (Class<?> controllerClass : controllerClasses) {
            Objects.requireNonNull(controllerClass, "controllerClass");

            RequestMapping classMapping = controllerClass.getDeclaredAnnotation(RequestMapping.class);
            List<String> classPaths = classMapping == null
                    ? List.of("")
                    : mergePathsOrDefaultEmpty(classMapping.value(), classMapping.path());
            Set<RequestMethod> classMethods = classMapping == null
                    ? Set.of()
                    : new LinkedHashSet<>(Arrays.asList(classMapping.method()));

            Method[] declaredMethods = controllerClass.getDeclaredMethods();
            Arrays.sort(declaredMethods, Comparator.comparing(Method::getName)
                    .thenComparing(Method::toGenericString));

            for (Method method : declaredMethods) {
                if (method.isSynthetic() || method.isBridge()) {
                    continue;
                }
                MethodMappingInfo mappingInfo = readMethodMapping(method);
                if (mappingInfo == null) {
                    continue;
                }

                Set<RequestMethod> combinedMethods = new LinkedHashSet<>(classMethods);
                combinedMethods.addAll(mappingInfo.methods());
                if (combinedMethods.isEmpty()) {
                    continue;
                }

                for (RequestMethod httpMethod : combinedMethods) {
                    for (String cp : classPaths) {
                        for (String mp : mappingInfo.paths()) {
                            endpoints.add(httpMethod.name() + " " + combinePaths(cp, mp));
                        }
                    }
                }
            }
        }

        return Collections.unmodifiableSet(endpoints);
    }

    public static String combinePaths(String classPath, String methodPath) {
        String c = Objects.requireNonNull(classPath, "classPath");
        String m = Objects.requireNonNull(methodPath, "methodPath");

        if (c.isEmpty() && m.isEmpty()) {
            return "/";
        }
        if (c.isEmpty()) {
            return (m.startsWith("/") || m.startsWith("${")) ? m : ("/" + m);
        }
        if (m.isEmpty()) {
            return (c.startsWith("/") || c.startsWith("${")) ? c : ("/" + c);
        }
        String prefix = (c.startsWith("/") || c.startsWith("${")) ? c : ("/" + c);
        if (prefix.endsWith("/") && m.startsWith("/")) {
            return prefix + m.substring(1);
        }
        if (!prefix.endsWith("/") && !m.startsWith("/")) {
            return prefix + "/" + m;
        }
        return prefix + m;
    }

    private static boolean isProductController(Class<?> clazz) {
        if (clazz.isAnnotation()) {
            return false;
        }
        return clazz.getDeclaredAnnotation(Controller.class) != null
                || clazz.getDeclaredAnnotation(RestController.class) != null;
    }

    private static MethodMappingInfo readMethodMapping(Method method) {
        RequestMapping req = method.getDeclaredAnnotation(RequestMapping.class);
        if (req != null) {
            return new MethodMappingInfo(
                    mergePathsOrDefaultEmpty(req.value(), req.path()),
                    new LinkedHashSet<>(Arrays.asList(req.method()))
            );
        }
        GetMapping get = method.getDeclaredAnnotation(GetMapping.class);
        if (get != null) {
            return new MethodMappingInfo(
                    mergePathsOrDefaultEmpty(get.value(), get.path()),
                    Set.of(RequestMethod.GET)
            );
        }
        PostMapping post = method.getDeclaredAnnotation(PostMapping.class);
        if (post != null) {
            return new MethodMappingInfo(
                    mergePathsOrDefaultEmpty(post.value(), post.path()),
                    Set.of(RequestMethod.POST)
            );
        }
        PutMapping put = method.getDeclaredAnnotation(PutMapping.class);
        if (put != null) {
            return new MethodMappingInfo(
                    mergePathsOrDefaultEmpty(put.value(), put.path()),
                    Set.of(RequestMethod.PUT)
            );
        }
        DeleteMapping delete = method.getDeclaredAnnotation(DeleteMapping.class);
        if (delete != null) {
            return new MethodMappingInfo(
                    mergePathsOrDefaultEmpty(delete.value(), delete.path()),
                    Set.of(RequestMethod.DELETE)
            );
        }
        PatchMapping patch = method.getDeclaredAnnotation(PatchMapping.class);
        if (patch != null) {
            return new MethodMappingInfo(
                    mergePathsOrDefaultEmpty(patch.value(), patch.path()),
                    Set.of(RequestMethod.PATCH)
            );
        }
        return null;
    }

    private static List<String> mergePathsOrDefaultEmpty(String[] valueArr, String[] pathArr) {
        Set<String> merged = new LinkedHashSet<>();
        if (valueArr != null) {
            merged.addAll(Arrays.asList(valueArr));
        }
        if (pathArr != null) {
            merged.addAll(Arrays.asList(pathArr));
        }
        if (merged.isEmpty()) {
            return List.of("");
        }
        return List.copyOf(merged);
    }

    private static String toBinaryClassName(Path relativeClassFile) {
        StringBuilder sb = new StringBuilder();
        int count = relativeClassFile.getNameCount();
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                sb.append('.');
            }
            sb.append(relativeClassFile.getName(i).toString());
        }
        String full = sb.toString();
        return full.substring(0, full.length() - CLASS_SUFFIX.length());
    }

    private static EndpointScanResult.Failed failScan(String detail) {
        return new EndpointScanResult.Failed(new ProgressIssue(
                PRODUCT_CLASSES_REL,
                "T4",
                "产品编译目录不存在或无法扫描：" + detail
        ));
    }

    private record MethodMappingInfo(List<String> paths, Set<RequestMethod> methods) {
    }
}
