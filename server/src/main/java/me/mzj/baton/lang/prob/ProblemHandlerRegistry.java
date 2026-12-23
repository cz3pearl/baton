package me.mzj.baton.lang.prob;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 问题表静态配置读取与实例级默认处理器注册表（规范五、11，计划 4.4）：
 * <ul>
 *   <li>{@link #empty()} 返回不可变且未注册任何处理器的默认空单例（供验证台 {@code prob.table_config} 隔离绑定）；</li>
 *   <li>{@link #createMutable()} 创建可变实例，供后续阶段 5–7 按 {@link ProblemKind} 逐个注册默认处理器并可经 {@link #freeze()} 封板；</li>
 *   <li>{@link #register(ProblemKind, ProblemDefaultHandler)} 拒绝空参数、不可变实例、链接期无自动处理问题（{@link ProblemDefaultAction#NONE}）及重复注册。</li>
 * </ul>
 */
public final class ProblemHandlerRegistry<C, R> {

    private static final ProblemHandlerRegistry<Object, Object> EMPTY = new ProblemHandlerRegistry<>(true);

    private final EnumMap<ProblemKind, ProblemDefaultHandler<C, R>> handlers = new EnumMap<>(ProblemKind.class);
    private boolean frozen;

    private ProblemHandlerRegistry(boolean frozen) {
        this.frozen = frozen;
    }

    @SuppressWarnings("unchecked")
    public static <C, R> ProblemHandlerRegistry<C, R> empty() {
        return (ProblemHandlerRegistry<C, R>) EMPTY;
    }

    public static <C, R> ProblemHandlerRegistry<C, R> createMutable() {
        return new ProblemHandlerRegistry<>(false);
    }

    public synchronized ProblemHandlerRegistry<C, R> freeze() {
        this.frozen = true;
        return this;
    }

    public synchronized boolean isFrozen() {
        return frozen;
    }

    public synchronized ProblemHandlerRegistry<C, R> register(
            ProblemKind kind,
            ProblemDefaultHandler<C, R> handler
    ) {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(handler, "handler");
        if (frozen) {
            throw new IllegalStateException("问题默认处理器注册表已冻结或为只读空实例，禁止注册: " + kind.label());
        }
        if (kind.defaultAction() == ProblemDefaultAction.NONE) {
            throw new IllegalArgumentException("无自动处理的链接期问题种类不允许注册默认处理器: " + kind.label());
        }
        if (handlers.containsKey(kind)) {
            throw new IllegalStateException("问题种类的默认处理器已注册，禁止重复覆盖: " + kind.label());
        }
        handlers.put(kind, handler);
        return this;
    }

    public synchronized boolean isRegistered(ProblemKind kind) {
        Objects.requireNonNull(kind, "kind");
        return handlers.containsKey(kind);
    }

    public synchronized Optional<ProblemDefaultHandler<C, R>> findHandler(ProblemKind kind) {
        Objects.requireNonNull(kind, "kind");
        return Optional.ofNullable(handlers.get(kind));
    }

    public synchronized ProblemConfigEntry entryFor(ProblemKind kind) {
        Objects.requireNonNull(kind, "kind");
        return ProblemConfigEntry.of(kind, handlers.containsKey(kind));
    }

    public synchronized List<ProblemConfigEntry> entries() {
        ProblemKind[] kinds = ProblemKind.values();
        List<ProblemConfigEntry> list = new ArrayList<>(kinds.length);
        for (ProblemKind kind : kinds) {
            list.add(ProblemConfigEntry.of(kind, handlers.containsKey(kind)));
        }
        return List.copyOf(list);
    }
}
