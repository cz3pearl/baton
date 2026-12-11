package me.mzj.baton.workbench;

/**
 * 验证台用例目录或用例文件缺失、损坏、编号冲突时抛出的异常。
 */
public final class CaseRepositoryException extends RuntimeException {

    public CaseRepositoryException(String message) {
        super(message);
    }

    public CaseRepositoryException(String message, Throwable cause) {
        super(message, cause);
    }
}
