package me.mzj.baton.lang.db;

import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link JdbcTransactions} 单元测试：验证回滚失败时绝不调用 {@code commit()}，也绝不把 {@code autoCommit}
 * 恢复回 {@code true}（按 JDBC 规范，事务未完成时恢复自动提交会隐式提交事务），而是直接关闭连接。
 */
class JdbcTransactionsTest {

    @Test
    void writeDoesNotCommitOrRestoreAutoCommitWhenActionFailsAndRollbackThrows() {
        RecordingConnection rec = new RecordingConnection(false, true);
        DataSource ds = singleConnectionDataSource(rec.proxy());

        RuntimeException boom = new RuntimeException("业务异常");
        assertThatThrownBy(() -> JdbcTransactions.write(ds, conn -> {
            throw boom;
        })).isSameAs(boom)
                .satisfies(ex -> assertThat(ex.getSuppressed())
                        .hasSize(1)
                        .allMatch(s -> s instanceof SQLException && s.getMessage().contains("模拟回滚失败")));

        assertThat(rec.commitCalls).isZero();
        assertThat(rec.rollbackCalls).isEqualTo(1);
        assertThat(rec.setAutoCommitFalseCalls).isEqualTo(1);
        assertThat(rec.setAutoCommitTrueCalls).isZero();
        assertThat(rec.autoCommit).isFalse();
        assertThat(rec.closeCalls).isEqualTo(1);
    }

    @Test
    void writeDoesNotRestoreAutoCommitWhenSqlFailsAndRollbackThrows() {
        RecordingConnection rec = new RecordingConnection(false, true);
        DataSource ds = singleConnectionDataSource(rec.proxy());

        assertThatThrownBy(() -> JdbcTransactions.write(ds, conn -> {
            throw new SQLException("SQL 执行失败");
        })).isInstanceOf(DbAccessException.class)
                .satisfies(ex -> {
                    assertThat(ex.getCause()).isInstanceOf(SQLException.class);
                    assertThat(ex.getCause().getSuppressed())
                            .hasSize(1)
                            .allMatch(s -> s instanceof SQLException && s.getMessage().contains("模拟回滚失败"));
                });

        assertThat(rec.commitCalls).isZero();
        assertThat(rec.rollbackCalls).isEqualTo(1);
        assertThat(rec.setAutoCommitTrueCalls).isZero();
        assertThat(rec.autoCommit).isFalse();
        assertThat(rec.closeCalls).isEqualTo(1);
    }

    @Test
    void writeDoesNotRestoreAutoCommitWhenCommitFailsAndSubsequentRollbackAlsoThrows() {
        RecordingConnection rec = new RecordingConnection(true, true);
        DataSource ds = singleConnectionDataSource(rec.proxy());

        assertThatThrownBy(() -> JdbcTransactions.write(ds, conn -> "ok"))
                .isInstanceOf(DbAccessException.class);

        assertThat(rec.commitCalls).isEqualTo(1);
        assertThat(rec.rollbackCalls).isEqualTo(1);
        assertThat(rec.setAutoCommitTrueCalls).isZero();
        assertThat(rec.autoCommit).isFalse();
        assertThat(rec.closeCalls).isEqualTo(1);
    }

    @Test
    void executeAndRollbackDoesNotCommitOrRestoreAutoCommitWhenNormalEndRollbackThrows() {
        RecordingConnection rec = new RecordingConnection(false, true);
        DataSource ds = singleConnectionDataSource(rec.proxy());

        assertThatThrownBy(() -> JdbcTransactions.executeAndRollback(ds, conn -> "preview-ok"))
                .isInstanceOf(DbAccessException.class)
                .hasMessageContaining("回滚预演事务失败");

        assertThat(rec.commitCalls).isZero();
        assertThat(rec.rollbackCalls).isEqualTo(1);
        assertThat(rec.setAutoCommitFalseCalls).isEqualTo(1);
        assertThat(rec.setAutoCommitTrueCalls).isZero();
        assertThat(rec.autoCommit).isFalse();
        assertThat(rec.closeCalls).isEqualTo(1);
    }

    @Test
    void executeAndRollbackDoesNotCommitOrRestoreAutoCommitWhenActionFailsAndRollbackThrows() {
        RecordingConnection rec = new RecordingConnection(false, true);
        DataSource ds = singleConnectionDataSource(rec.proxy());

        RuntimeException boom = new RuntimeException("预演中途异常");
        assertThatThrownBy(() -> JdbcTransactions.executeAndRollback(ds, conn -> {
            throw boom;
        })).isSameAs(boom);

        assertThat(rec.commitCalls).isZero();
        assertThat(rec.rollbackCalls).isEqualTo(1);
        assertThat(rec.setAutoCommitTrueCalls).isZero();
        assertThat(rec.autoCommit).isFalse();
        assertThat(rec.closeCalls).isEqualTo(1);
    }

    @Test
    void autoCommitIsRestoredNormallyAfterSuccessfulCommitOrSuccessfulRollback() {
        // 1. write 正常提交
        RecordingConnection commitOk = new RecordingConnection(false, false);
        String out = JdbcTransactions.write(singleConnectionDataSource(commitOk.proxy()), conn -> "done");
        assertThat(out).isEqualTo("done");
        assertThat(commitOk.commitCalls).isEqualTo(1);
        assertThat(commitOk.rollbackCalls).isZero();
        assertThat(commitOk.setAutoCommitTrueCalls).isEqualTo(1);
        assertThat(commitOk.autoCommit).isTrue();
        assertThat(commitOk.closeCalls).isEqualTo(1);

        // 2. write 异常后回滚成功
        RecordingConnection rollbackOk = new RecordingConnection(false, false);
        assertThatThrownBy(() -> JdbcTransactions.write(singleConnectionDataSource(rollbackOk.proxy()), conn -> {
            throw new IllegalStateException("触发正常回滚");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(rollbackOk.commitCalls).isZero();
        assertThat(rollbackOk.rollbackCalls).isEqualTo(1);
        assertThat(rollbackOk.setAutoCommitTrueCalls).isEqualTo(1);
        assertThat(rollbackOk.autoCommit).isTrue();
        assertThat(rollbackOk.closeCalls).isEqualTo(1);

        // 3. executeAndRollback 正常回滚成功
        RecordingConnection previewOk = new RecordingConnection(false, false);
        String prev = JdbcTransactions.executeAndRollback(singleConnectionDataSource(previewOk.proxy()), conn -> "p");
        assertThat(prev).isEqualTo("p");
        assertThat(previewOk.commitCalls).isZero();
        assertThat(previewOk.rollbackCalls).isEqualTo(1);
        assertThat(previewOk.setAutoCommitTrueCalls).isEqualTo(1);
        assertThat(previewOk.autoCommit).isTrue();
        assertThat(previewOk.closeCalls).isEqualTo(1);
    }

    private static DataSource singleConnectionDataSource(Connection conn) {
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        return conn;
                    }
                    throw new UnsupportedOperationException(method.getName());
                }
        );
    }

    private static final class RecordingConnection {
        private final boolean failOnCommit;
        private final boolean failOnRollback;
        boolean autoCommit = true;
        int commitCalls;
        int rollbackCalls;
        int setAutoCommitTrueCalls;
        int setAutoCommitFalseCalls;
        int closeCalls;

        private RecordingConnection(boolean failOnCommit, boolean failOnRollback) {
            this.failOnCommit = failOnCommit;
            this.failOnRollback = failOnRollback;
        }

        Connection proxy() {
            return (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class},
                    (p, method, args) -> switch (method.getName()) {
                        case "getAutoCommit" -> autoCommit;
                        case "setAutoCommit" -> {
                            boolean val = (Boolean) args[0];
                            autoCommit = val;
                            if (val) {
                                setAutoCommitTrueCalls++;
                            } else {
                                setAutoCommitFalseCalls++;
                            }
                            yield null;
                        }
                        case "commit" -> {
                            commitCalls++;
                            if (failOnCommit) {
                                throw new SQLException("模拟提交失败");
                            }
                            yield null;
                        }
                        case "rollback" -> {
                            rollbackCalls++;
                            if (failOnRollback) {
                                throw new SQLException("模拟回滚失败");
                            }
                            yield null;
                        }
                        case "close" -> {
                            closeCalls++;
                            yield null;
                        }
                        case "isClosed" -> closeCalls > 0;
                        case "toString" -> "RecordingConnection";
                        default -> throw new UnsupportedOperationException(method.getName());
                    }
            );
        }
    }
}
