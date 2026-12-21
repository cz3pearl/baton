package me.mzj.baton.progress;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Tags;
import org.junit.jupiter.api.Test;

import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * T3 测试方法与 ui-smoke 标签检查器：不触发类静态初始化，按 ①→②→③→④ 串行短路核对。
 */
public final class TestMethodInspector {

    private static final String UI_SMOKE_TAG = "ui-smoke";

    private TestMethodInspector() {
    }

    public static Optional<ProgressIssue> verifyTestReference(
            String noteFile,
            String featureId,
            String testRef,
            boolean requireUiSmokeTag,
            ClassLoader classLoader
    ) {
        Objects.requireNonNull(noteFile, "noteFile");
        Objects.requireNonNull(featureId, "featureId");
        Objects.requireNonNull(testRef, "testRef");
        Objects.requireNonNull(classLoader, "classLoader");

        int hashIdx = testRef.indexOf('#');
        if (hashIdx <= 0 || hashIdx == testRef.length() - 1 || testRef.indexOf('#', hashIdx + 1) >= 0) {
            return Optional.of(new ProgressIssue(
                    noteFile,
                    "T3",
                    "功能 " + featureId + " 试验的测试方法引用格式不合法：" + testRef
            ));
        }

        String className = testRef.substring(0, hashIdx);
        String methodName = testRef.substring(hashIdx + 1);

        // ① 只加载、不初始化
        Class<?> targetClass;
        try {
            targetClass = Class.forName(className, false, classLoader);
        } catch (ClassNotFoundException | LinkageError ex) {
            return Optional.of(new ProgressIssue(
                    noteFile,
                    "T3",
                    "功能 " + featureId + " 试验的测试类不存在：" + className
            ));
        }

        // ② 仅查所写类自身声明的非合成、非桥接同名方法
        Method[] declaredMethods;
        try {
            declaredMethods = targetClass.getDeclaredMethods();
        } catch (LinkageError ex) {
            return Optional.of(new ProgressIssue(
                    noteFile,
                    "T3",
                    "功能 " + featureId + " 试验的测试类无法读取声明方法：" + className
            ));
        }

        List<Method> candidates = new ArrayList<>();
        for (Method m : declaredMethods) {
            if (!m.isSynthetic() && !m.isBridge() && methodName.equals(m.getName())) {
                candidates.add(m);
            }
        }
        if (candidates.isEmpty()) {
            return Optional.of(new ProgressIssue(
                    noteFile,
                    "T3",
                    "功能 " + featureId + " 试验的测试方法不存在：" + testRef
            ));
        }

        // ③ 存在唯一同名 @Test 方法，且非 private/static/abstract、返回 void
        List<Method> testMethods = new ArrayList<>();
        for (Method candidate : candidates) {
            if (candidate.isAnnotationPresent(Test.class)) {
                testMethods.add(candidate);
            }
        }
        if (testMethods.size() != 1) {
            return Optional.of(new ProgressIssue(
                    noteFile,
                    "T3",
                    "功能 " + featureId + " 试验指向的方法不是合法的 @Test 测试方法：" + testRef
            ));
        }

        Method targetMethod = testMethods.get(0);
        int modifiers = targetMethod.getModifiers();
        if (Modifier.isPrivate(modifiers)
                || Modifier.isStatic(modifiers)
                || Modifier.isAbstract(modifiers)
                || targetMethod.getReturnType() != void.class) {
            return Optional.of(new ProgressIssue(
                    noteFile,
                    "T3",
                    "功能 " + featureId + " 试验指向的方法不是合法的 @Test 测试方法：" + testRef
            ));
        }

        // ④ 页面类试验须带 ui-smoke 标签（只认方法自身及所写类沿 superclass 链，不认外围类与自定义组合元注解）
        if (requireUiSmokeTag && !hasUiSmokeTag(targetMethod, targetClass)) {
            return Optional.of(new ProgressIssue(
                    noteFile,
                    "T3",
                    "功能 " + featureId + " 页面试验的测试方法未带 ui-smoke 标签：" + testRef
            ));
        }

        return Optional.empty();
    }

    private static boolean hasUiSmokeTag(Method method, Class<?> targetClass) {
        if (hasDeclaredUiSmokeTag(method)) {
            return true;
        }
        for (Class<?> c = targetClass; c != null && c != Object.class; c = c.getSuperclass()) {
            if (hasDeclaredUiSmokeTag(c)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasDeclaredUiSmokeTag(AnnotatedElement element) {
        for (Tag tag : element.getDeclaredAnnotationsByType(Tag.class)) {
            if (UI_SMOKE_TAG.equals(tag.value())) {
                return true;
            }
        }
        Tags container = element.getDeclaredAnnotation(Tags.class);
        if (container != null) {
            for (Tag tag : container.value()) {
                if (UI_SMOKE_TAG.equals(tag.value())) {
                    return true;
                }
            }
        }
        return false;
    }
}
