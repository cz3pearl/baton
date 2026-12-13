package me.mzj.baton.lang.db;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * 约束冲突识别（{@link DbConstraintClassifier}）的真实 SQL 反向与抗注入核对套件（H2 与 MySQL 双端共用）：
 * <ol>
 *   <li>真实触发白名单外的 4 类约束：{@code uk_type_design_name}、{@code uk_type_version_unversioned}、
 *       {@code chk_type_field_value_mode}、{@code fk_type_version_type}，断言均不归为 {@code STORAGE_CONFLICT}；</li>
 *   <li>真实触发白名单内与白名单外的约束，并让冲突数据值中内嵌另一个白名单约束名（甚至伪造 MySQL {@code for key '...'} 片段），
 *       断言固定位置提取出的始终是数据库真正违反的那条约束名。</li>
 * </ol>
 */
public final class ConstraintReverseVerification {

    private ConstraintReverseVerification() {
    }

    public static String verifyAll(DataSource dataSource, String engineLabel) throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            TypeLibraryTestCleaner.clearAllTypeTables(conn);

            // 1. 白名单外唯一键 uk_type_design_name（且设计名故意取白名单内的约束名 "uk_type_field_name"）
            long design1 = insertReturningId(conn,
                    "INSERT INTO type_design (name, status) VALUES ('uk_type_field_name', 'OPEN')");
            SQLException dupDesignEx = expectSqlException(() -> insertReturningId(conn,
                    "INSERT INTO type_design (name, status) VALUES ('uk_type_field_name', 'OPEN')"));
            assertThat(DbConstraintClassifier.extractConstraintName(dupDesignEx))
                    .as(engineLabel + ": uk_type_design_name（冲突值为 uk_type_field_name）应准确提取 uk_type_design_name")
                    .isEqualTo(Optional.of("uk_type_design_name"));
            assertThat(DbConstraintClassifier.isStorageConflict(dupDesignEx))
                    .as(engineLabel + ": uk_type_design_name 不属于 STORAGE_CONFLICT")
                    .isFalse();

            // 2. 白名单外唯一键 uk_type_version_unversioned（同一静态类型在两个设计下各插一条草稿）
            long design2 = insertReturningId(conn,
                    "INSERT INTO type_design (name, status) VALUES ('第二个设计', 'OPEN')");
            long staticDefId = insertReturningId(conn,
                    "INSERT INTO type_def (full_name, kind) VALUES ('def/rev/item', 'STATIC')");
            long draftVerId = insertReturningId(conn, """
                    INSERT INTO type_version (
                        type_id, status, unversioned_marker, category, design_id, package_seq,
                        name, sentence, language_version, deprecated
                    ) VALUES (%d, 'DRAFT', 1, 'COMPOSITE', %d, 1, '草稿一', '{a}。', '9.15', 0)
                    """.formatted(staticDefId, design1));
            SQLException dupUnverEx = expectSqlException(() -> insertReturningId(conn, """
                    INSERT INTO type_version (
                        type_id, status, unversioned_marker, category, design_id, package_seq,
                        name, sentence, language_version, deprecated
                    ) VALUES (%d, 'DRAFT', 1, 'COMPOSITE', %d, 1, '草稿二', '{a}。', '9.15', 0)
                    """.formatted(staticDefId, design2)));
            assertThat(DbConstraintClassifier.extractConstraintName(dupUnverEx))
                    .as(engineLabel + ": uk_type_version_unversioned 应准确提取约束名")
                    .isEqualTo(Optional.of("uk_type_version_unversioned"));
            assertThat(DbConstraintClassifier.isStorageConflict(dupUnverEx))
                    .as(engineLabel + ": uk_type_version_unversioned 不属于 STORAGE_CONFLICT")
                    .isFalse();

            // 3. 白名单外 CHECK 约束 chk_type_field_value_mode（value_mode='REF' 但两个引用外键均为空）
            SQLException badValueModeEx = expectSqlException(() -> insertReturningId(conn, """
                    INSERT INTO type_field (
                        version_id, seq, identifier, name, quantity, value_mode
                    ) VALUES (%d, 1, 'bad_ref', '坏引用方式', 'REQUIRED', 'REF')
                    """.formatted(draftVerId)));
            assertThat(DbConstraintClassifier.extractConstraintName(badValueModeEx))
                    .as(engineLabel + ": chk_type_field_value_mode 应准确提取约束名")
                    .isEqualTo(Optional.of("chk_type_field_value_mode"));
            assertThat(DbConstraintClassifier.isStorageConflict(badValueModeEx))
                    .as(engineLabel + ": chk_type_field_value_mode 不属于 STORAGE_CONFLICT")
                    .isFalse();

            // 4. 白名单外外键约束 fk_type_version_type（指向不存在的 type_id）
            SQLException fkEx = expectSqlException(() -> insertReturningId(conn, """
                    INSERT INTO type_version (
                        type_id, status, unversioned_marker, category, design_id, package_seq,
                        name, sentence, language_version, deprecated
                    ) VALUES (999999999, 'DRAFT', 1, 'COMPOSITE', %d, 2, '悬空外键', '{a}。', '9.15', 0)
                    """.formatted(design1)));
            assertThat(DbConstraintClassifier.extractConstraintName(fkEx))
                    .as(engineLabel + ": 外键冲突应被门控一排除，返回 Optional.empty()")
                    .isEmpty();
            assertThat(DbConstraintClassifier.isStorageConflict(fkEx))
                    .as(engineLabel + ": 外键冲突绝不归为 STORAGE_CONFLICT")
                    .isFalse();

            // 5. 白名单内约束抗干扰测试 A：违反 uk_type_field_identifier，但字段标识符本身写成 "uk_type_param_identifier"
            insertReturningId(conn, """
                    INSERT INTO type_field (
                        version_id, seq, identifier, name, quantity, value_mode, type_ref_kind, type_def_ref_id
                    ) VALUES (%d, 1, 'uk_type_param_identifier', '字段甲', 'REQUIRED', 'TYPE', 'DRAFT', %d)
                    """.formatted(draftVerId, staticDefId));
            SQLException dupFieldIdEx = expectSqlException(() -> insertReturningId(conn, """
                    INSERT INTO type_field (
                        version_id, seq, identifier, name, quantity, value_mode, type_ref_kind, type_def_ref_id
                    ) VALUES (%d, 2, 'uk_type_param_identifier', '字段乙', 'REQUIRED', 'TYPE', 'DRAFT', %d)
                    """.formatted(draftVerId, staticDefId)));
            assertThat(DbConstraintClassifier.extractConstraintName(dupFieldIdEx))
                    .as(engineLabel + ": 冲突值含 uk_type_param_identifier 时，提取出的必须是真正违反的 uk_type_field_identifier")
                    .isEqualTo(Optional.of("uk_type_field_identifier"));
            assertThat(DbConstraintClassifier.isStorageConflict(dupFieldIdEx)).isTrue();

            // 6. 白名单内约束抗干扰测试 B：违反 uk_type_field_name，字段名中故意伪造 "x' for key 'type_param.uk_type_param_name"
            String adversarialFieldName = "x' for key 'type_param.uk_type_param_name";
            insertFieldWithName(conn, draftVerId, 3, "f_adv_1", adversarialFieldName, staticDefId);
            SQLException dupFieldNameEx = expectSqlException(
                    () -> insertFieldWithName(conn, draftVerId, 4, "f_adv_2", adversarialFieldName, staticDefId)
            );
            assertThat(DbConstraintClassifier.extractConstraintName(dupFieldNameEx))
                    .as(engineLabel + ": 冲突值伪造 for key 片段时，提取出的仍是真正违反的 uk_type_field_name")
                    .isEqualTo(Optional.of("uk_type_field_name"));
            assertThat(DbConstraintClassifier.isStorageConflict(dupFieldNameEx)).isTrue();

            // 7. 白名单外数值列越界（MySQL 同样报 SQLState=22001 但 errorCode=1264，H2 报 22004：绝不能误判为文字过长）
            SQLException numericOverflowEx = expectSqlException(() -> insertReturningId(conn, """
                    INSERT INTO type_version (
                        type_id, status, unversioned_marker, category, design_id, package_seq,
                        name, sentence, language_version, deprecated
                    ) VALUES (%d, 'DRAFT', 1, 'COMPOSITE', %d, 99, '数值越界', '{a}。', '9.15', 999)
                    """.formatted(staticDefId, design2)));
            assertThat(DbConstraintClassifier.isValueTooLong(numericOverflowEx))
                    .as(engineLabel + ": TINYINT 数值越界不能误判为文字过长")
                    .isFalse();
            assertThat(DbConstraintClassifier.isStorageConflict(numericOverflowEx))
                    .as(engineLabel + ": TINYINT 数值越界不能归为 STORAGE_CONFLICT")
                    .isFalse();

            // 8. 文字列超过 VARCHAR 列宽（H2 22001/22001，MySQL 22001/1406）应准确识别为值过长并归为 STORAGE_CONFLICT
            String overlongDesignName = "超".repeat(129);
            SQLException tooLongEx = expectSqlException(() -> {
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO type_design (name, status) VALUES (?, 'OPEN')")) {
                    ps.setString(1, overlongDesignName);
                    ps.executeUpdate();
                }
            });
            assertThat(DbConstraintClassifier.isValueTooLong(tooLongEx))
                    .as(engineLabel + ": VARCHAR(128) 写入 129 字符应识别为 isValueTooLong")
                    .isTrue();
            assertThat(DbConstraintClassifier.isStorageConflict(tooLongEx))
                    .as(engineLabel + ": 文字列超过列宽应归为 STORAGE_CONFLICT")
                    .isTrue();

            TypeLibraryTestCleaner.clearAllTypeTables(conn);
            return engineLabel + " 反向约束核对全部通过：名单外 5 项（uk_type_design_name、uk_type_version_unversioned、"
                    + "chk_type_field_value_mode、fk_type_version_type、TINYINT 数值越界）均未归为 STORAGE_CONFLICT；"
                    + "冲突值内嵌其他约束名的 2 项及 VARCHAR 超长识别均准确命中";
        }
    }

    private static void insertFieldWithName(
            Connection conn,
            long versionId,
            int seq,
            String identifier,
            String fieldName,
            long typeDefId
    ) throws SQLException {
        String sql = "INSERT INTO type_field ("
                + "version_id, seq, identifier, name, quantity, value_mode, type_ref_kind, type_def_ref_id"
                + ") VALUES (?, ?, ?, ?, 'REQUIRED', 'TYPE', 'DRAFT', ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, versionId);
            ps.setInt(2, seq);
            ps.setString(3, identifier);
            ps.setString(4, fieldName);
            ps.setLong(5, typeDefId);
            ps.executeUpdate();
        }
    }

    private static long insertReturningId(Connection conn, String sql) throws SQLException {
        try (Statement stmt = conn.createStatement()) {
            stmt.executeUpdate(sql, Statement.RETURN_GENERATED_KEYS);
            try (ResultSet keys = stmt.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new SQLException("未返回自增主键: " + sql);
                }
                return keys.getLong(1);
            }
        }
    }

    @FunctionalInterface
    private interface SqlRunnable {
        void run() throws SQLException;
    }

    private static SQLException expectSqlException(SqlRunnable action) {
        try {
            action.run();
            fail("预期数据库应抛出约束冲突 SQLException，实际却执行成功");
            return null;
        } catch (SQLException ex) {
            return ex;
        }
    }
}
