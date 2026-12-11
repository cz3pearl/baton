package me.mzj.baton.lang.model;

import java.io.IOException;
import java.io.InputStream;

/**
 * 内置类型 def/core/* 加载入口：唯一来源为构建期打入类路径的 /baton/types/builtin.json，不做其他兜底。
 */
public final class BuiltinTypes {

    public static final String CLASSPATH_RESOURCE = "/baton/types/builtin.json";

    private static final class Holder {
        private static final TypePackage BUILTIN_PACKAGE = loadFromClasspath(CLASSPATH_RESOURCE);
    }

    private BuiltinTypes() {
    }

    public static TypePackage packageDef() {
        return Holder.BUILTIN_PACKAGE;
    }

    static TypePackage loadFromClasspath(String resourcePath) {
        try (InputStream in = BuiltinTypes.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IllegalStateException("类路径中找不到内置类型文件: " + resourcePath);
            }
            byte[] bytes = in.readAllBytes();
            TypePackage pkg = TypePackageReader.read(bytes);
            if (pkg.packageKind() != PackageKind.BUILTIN) {
                throw new IllegalStateException("内置类型文件的 package 必须为“内置”: " + resourcePath);
            }
            return pkg;
        } catch (IOException ex) {
            throw new IllegalStateException("读取内置类型文件失败: " + resourcePath, ex);
        }
    }
}
