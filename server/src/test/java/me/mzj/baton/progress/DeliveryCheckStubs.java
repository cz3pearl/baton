package me.mzj.baton.progress;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Tags;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

final class DeliveryCheckStubs {

    private DeliveryCheckStubs() {
    }

    // 1. 类自身标 @Tag("ui-smoke")
    @Tag("ui-smoke")
    static final class ClassTaggedSmokeStub {
        @Test
        void smokeOnClass() {
        }
    }

    // 2. 超类标 @Tag("ui-smoke")，子类经 @Inherited 继承（子类同时标其他标签验证不发生遮蔽）
    @Tag("ui-smoke")
    static abstract class BaseSmokeTaggedStub {
        @Test
        void onlyOnSuperclass() {
        }
    }

    @Tag("other-tag")
    static final class InheritedSmokeChildStub extends BaseSmokeTaggedStub {
        @Test
        void smokeFromParent() {
        }
    }

    // 3. 方法自身标 @Tag("ui-smoke")（通过 @Tags 容器注解同时验证 @Tags 支持）
    static final class MethodTaggedSmokeStub {
        @Test
        @Tags({@Tag("ui-smoke"), @Tag("fast")})
        void smokeOnMethod() {
        }
    }

    // 4. 接口测试桩（无 ui-smoke 标签）及普通非 @Test 辅助方法
    static final class ApiPlainStub {
        @Test
        void verifyItemsEndpoint() {
        }

        void helperNotATest() {
        }
    }

    // 5. 标签只在外围类上，内部类与方法均无标签（T3 反例用）
    @Tag("ui-smoke")
    static final class OuterTaggedHolder {
        static final class InnerUntaggedStub {
            @Test
            void smokeOnlyOnEnclosing() {
            }
        }
    }

    // 6. T4 基线桩控制器（不标 @Controller / @RestController，不进 Spring 上下文）
    @RequestMapping("/api/stub")
    static final class ApiRoutesStub {
        @GetMapping("/items")
        void listItems() {
        }

        @PostMapping("/items/{id}")
        void updateItem() {
        }
    }

    // 7. 静态初始化炸弹桩：证明 T3 与 T4 加载类与反射检查全程不触发 static {} 初始化
    static final class StaticInitBombStub {
        static {
            if (true) {
                throw new ExceptionInInitializerError("T3/T4 检查严禁触发被检类的静态初始化");
            }
        }

        @Test
        @Tag("ui-smoke")
        void bombSmoke() {
        }

        @GetMapping("/api/stub/bomb")
        void bombRoute() {
        }
    }

    // 8. T4 提取规则专项测试桩（均无 @Controller / @RestController）
    @RequestMapping("/api/class-only")
    static final class ClassOnlyPathStub {
        @GetMapping
        void getRoot() {
        }

        @PostMapping
        void postRoot() {
        }
    }

    @RequestMapping(path = {"/api/v1", "/api/v2/"})
    static final class MultiValueCartesianStub {
        @RequestMapping(
                value = {"items", "/records/"},
                method = {RequestMethod.GET, RequestMethod.POST}
        )
        void handleMulti() {
        }
    }

    @RequestMapping(value = "/api/merged-methods", method = RequestMethod.GET)
    static final class MergedMethodsStub {
        @PostMapping("/submit")
        void getAndPostUnion() {
        }

        @RequestMapping("/inherit-class-method")
        void onlyClassMethod() {
        }
    }

    static final class MethodlessRequestMappingStub {
        @RequestMapping("${server.error.path:${error.path:/error}}")
        void errorFallback() {
        }
    }

    // 9. T3 签名与自定义组合元注解边界桩
    @Target({ElementType.TYPE, ElementType.METHOD})
    @Retention(RetentionPolicy.RUNTIME)
    @Tag("ui-smoke")
    @interface CustomComposedSmokeAnnotation {
    }

    @CustomComposedSmokeAnnotation
    static final class SignatureEdgeCaseStub {
        @Test
        private void privateAnnotated() {
        }

        @Test
        static void staticAnnotated() {
        }

        @Test
        String nonVoidAnnotated() {
            return "bad";
        }

        @Test
        void overloadedMethod() {
        }

        @Test
        void overloadedMethod(String arg) {
        }

        @Test
        @CustomComposedSmokeAnnotation
        void onlyCustomMetaAnnotated() {
        }
    }
}
