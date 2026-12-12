package me.mzj.baton.lang.db;

import me.mzj.baton.lang.cases.H2SandboxDatabase;
import me.mzj.baton.lang.cases.SampleFiles;
import me.mzj.baton.lang.check.CheckResult;
import me.mzj.baton.lang.check.StaticChecker;
import me.mzj.baton.lang.model.FinalizedEntryReader;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;
import me.mzj.baton.lang.model.TypePackage;
import me.mzj.baton.lang.model.TypePackageReader;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link JdbcTypeCatalog} 与 {@link DbConstraintClassifier} 单元测试（H2 沙盒）：
 * 反向约束核对、跨条目检查顺序、事务原子回滚、MySQL 检查库名白名单护栏及与 {@link StaticChecker} 的接口协同。
 */
class JdbcTypeCatalogUnitTest {

    @Test
    void reverseConstraintTestsRejectNonWhitelistedConstraintsAndResistValueCollisionOnH2() throws Exception {
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(false)) {
            String summary = ConstraintReverseVerification.verifyAll(sandbox.dataSource(), "H2");
            assertThat(summary).contains("H2 反向约束核对全部通过");
        }
    }

    @Test
    void crossItemReferenceErrorTakesPrecedenceOverEarlierItemStorageConflictAndLeavesZeroDirtyRows() throws Exception {
        // finalized[0] 字段重名（STORAGE_CONFLICT），但紧随的设计包引用了不存在的已定稿版本（REFERENCE_UNRESOLVED）：
        // 必须整批先过第 2 步引用检查，报 REFERENCE_UNRESOLVED，且库中不写入任何 finalized 或设计记录
        FinalizedEntrySpec conflictFin = FinalizedEntryReader.readEntry("""
                {
                  "identifier": "def/u/first_conflict",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "name": "重名字段定稿条目",
                  "sentence": "{a}，{b}。",
                  "fields": [
                    { "identifier": "a", "name": "重名", "quantity": "必填", "type": "def/core/text", "description": "一" },
                    { "identifier": "b", "name": "重名", "quantity": "必填", "type": "def/core/text", "description": "二" }
                  ]
                }
                """, true);

        TypePackage unresolvedPkg = TypePackageReader.read("""
                {
                  "format": "baton-types/2",
                  "language_version": "9.15",
                  "package": "设计",
                  "design": { "name": "后项坏引用" },
                  "types": [
                    {
                      "identifier": "def/u/later_bad_ref",
                      "name": "坏引用",
                      "sentence": "{x}。",
                      "fields": [
                        { "identifier": "x", "name": "值", "quantity": "必填", "type": "def/u/missing@1" }
                      ]
                    }
                  ]
                }
                """.getBytes(StandardCharsets.UTF_8));

        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            JdbcTypeCatalog catalog = new JdbcTypeCatalog(sandbox.dataSource());
            assertThatThrownBy(() -> catalog.storeFinalizedAndDesignPackage(List.of(conflictFin), unresolvedPkg))
                    .isInstanceOf(DbStorageException.class)
                    .extracting(ex -> ((DbStorageException) ex).code())
                    .isEqualTo(DbStorageErrorCode.REFERENCE_UNRESOLVED);

            assertThat(catalog.listFinalizedEntries()).isEmpty();
        }
    }

    @Test
    void transactionRollsBackCompletelyWhenSecondFinalizedEntryHitsDatabaseStorageConflict() throws Exception {
        FinalizedEntrySpec validFirst = FinalizedEntryReader.readEntry("""
                {
                  "identifier": "def/u/clean_first",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "name": "合法首项",
                  "sentence": "{a}。",
                  "fields": [
                    { "identifier": "a", "name": "甲", "quantity": "必填", "type": "def/core/text", "description": "说明" }
                  ]
                }
                """, true);
        FinalizedEntrySpec badSecond = FinalizedEntryReader.readEntry("""
                {
                  "identifier": "def/u/bad_second",
                  "version": 1,
                  "upgrade_reason": "自身修改",
                  "name": "次项冲突",
                  "sentence": "{a}，{b}。",
                  "fields": [
                    { "identifier": "a", "name": "同名", "quantity": "必填", "type": "def/core/text", "description": "一" },
                    { "identifier": "b", "name": "同名", "quantity": "必填", "type": "def/core/text", "description": "二" }
                  ]
                }
                """, true);

        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            JdbcTypeCatalog catalog = new JdbcTypeCatalog(sandbox.dataSource());
            assertThatThrownBy(() -> catalog.storeFinalizedEntries(List.of(validFirst, badSecond), "9.15"))
                    .isInstanceOf(DbStorageException.class)
                    .extracting(ex -> ((DbStorageException) ex).code())
                    .isEqualTo(DbStorageErrorCode.STORAGE_CONFLICT);

            // 验证首项插入的 type_def 与 type_version 也已随整个事务完整回滚
            assertThat(catalog.findFinalized("def/u/clean_first", 1)).isEmpty();
            try (Connection conn = sandbox.dataSource().getConnection();
                 PreparedStatement ps = conn.prepareStatement(
                         "SELECT COUNT(*) FROM type_def WHERE full_name LIKE 'def/u/%'");
                 ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // 单独存入合法首项后，核对 type_version.finalized_at 为写入时的当前时间（不写死历史日期）
            long beforeMillis = System.currentTimeMillis() - 5_000L;
            List<Long> ids = catalog.storeFinalizedEntries(List.of(validFirst), "9.15");
            long afterMillis = System.currentTimeMillis() + 5_000L;
            try (Connection conn = sandbox.dataSource().getConnection();
                 PreparedStatement ps = conn.prepareStatement(
                         "SELECT finalized_at FROM type_version WHERE id = ?")) {
                ps.setLong(1, ids.get(0));
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    long storedMillis = rs.getTimestamp(1).getTime();
                    assertThat(storedMillis).isBetween(beforeMillis, afterMillis);
                }
            }
        }
    }

    @Test
    void jdbcTypeCatalogWorksDirectlyAsTypeCatalogForStaticCheckerOnSamplesAndGoal() throws Exception {
        for (String sampleFile : List.of("samples.json", "goal.json")) {
            TypePackage pkg = TypePackageReader.read(SampleFiles.readSampleBytes(sampleFile));
            try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
                JdbcTypeCatalog catalog = new JdbcTypeCatalog(sandbox.dataSource());
                catalog.storeDesignPackage(pkg);
                CheckResult checkResult = StaticChecker.checkDesignPackage(pkg, catalog);
                assertThat(checkResult.errors())
                        .as("StaticChecker 基于 JdbcTypeCatalog 检查 " + sampleFile + " 应零报错")
                        .isEmpty();
            }
        }
    }

    @Test
    void mysqlTestDatabaseNameWhitelistOnlyAllowsBatonCheckPrefix() {
        assertThat(MySqlTypeCatalogTest.extractAndValidateCheckDbName(
                "jdbc:mysql://127.0.0.1:3306/baton_check_22?useUnicode=true&characterEncoding=utf8"
        )).isEqualTo("baton_check_22");

        for (String rejectedUrl : List.of(
                "jdbc:mysql://127.0.0.1:3306/baton?useUnicode=true",
                "jdbc:mysql://127.0.0.1:3306/baton_prod",
                "jdbc:mysql://127.0.0.1:3306/baton_check_",
                "jdbc:mysql://127.0.0.1:3306/other_db",
                "jdbc:mysql://127.0.0.1:3306/"
        )) {
            assertThatThrownBy(() -> MySqlTypeCatalogTest.extractAndValidateCheckDbName(rejectedUrl))
                    .as("必须拒绝非 baton_check_ 开头的库: " + rejectedUrl)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
