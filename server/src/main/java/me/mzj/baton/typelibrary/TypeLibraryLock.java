package me.mzj.baton.typelibrary;

import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * 类型库与执行计划模块跨服务共用的模块级公平锁组件（计划 3.4，单实例部署）：
 * <ul>
 *   <li>内部封装唯一的公平可重入锁 {@code new ReentrantLock(true)}；</li>
 *   <li>同时注入 {@link TypeLibraryService} 与 {@code ExecutionPlanService}，保证全部 {@code /api/type-library/*}
 *       与 {@code /api/executions/*} 的只读查询、只读预览、预演核验与写事务全程串行执行，
 *       消除并发定稿、级联升版或标为不再推荐与依赖树链接预览、准备执行或计划读取交错时的读取撕裂隐患。</li>
 * </ul>
 */
@Component
public class TypeLibraryLock {

    private final ReentrantLock lock = new ReentrantLock(true);

    public <T> T withLock(Supplier<T> action) {
        Objects.requireNonNull(action, "action");
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    public boolean isFair() {
        return lock.isFair();
    }
}
