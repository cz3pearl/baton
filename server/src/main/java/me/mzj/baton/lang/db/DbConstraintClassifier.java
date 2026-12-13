package me.mzj.baton.lang.db;

import java.sql.SQLException;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 数据库约束冲突识别器（兼容 H2 与 MySQL）：
 * <ol>
 *   <li>先按 {@code SQLState} 与厂商 {@code errorCode} 区分唯一键冲突与 CHECK 冲突（门控一，排除外键、连接、语法等其他错误）；</li>
 *   <li>再从两端报错信息的固定结构位置提取真正的约束名（不在整段报错中做子串/词边界搜索，防止输入冲突值含约束名造成误判）；</li>
 *   <li>仅当提取出的约束名与 {@code docs/tests/README.md} 第三节第 5 小节列出的 7 条内容约束精确相等时，才归为 {@code STORAGE_CONFLICT}。</li>
 * </ol>
 */
public final class DbConstraintClassifier {

    /**
     * README 第三节第 5 小节列出的唯一归为 {@code STORAGE_CONFLICT} 的 7 条表级约束。
     */
    public static final Set<String> STORAGE_CONFLICT_CONSTRAINTS = Set.of(
            "uk_type_param_identifier",
            "uk_type_param_name",
            "uk_type_field_identifier",
            "uk_type_field_name",
            "uk_type_field_arg_param",
            "uk_type_version_no",
            "chk_type_field_quantity"
    );

    // H2 唯一键冲突 (SQLState 23505): 开头固定格式 Unique index or primary key violation: "public.<name>_INDEX_<n> ON ...
    private static final Pattern H2_UNIQUE_PATTERN = Pattern.compile(
            "\\AUnique index or primary key violation: \"(?:[a-z0-9_]+\\.)?([a-z0-9_]+?)_index_[a-z0-9]+ on ",
            Pattern.CASE_INSENSITIVE
    );

    // H2 CHECK 冲突 (SQLState 23513): 开头固定格式 Check constraint violation: "<name>: ...
    private static final Pattern H2_CHECK_PATTERN = Pattern.compile(
            "\\ACheck constraint violation: \"(?:[a-z0-9_]+\\.)?([a-z0-9_]+): ",
            Pattern.CASE_INSENSITIVE
    );

    // MySQL 唯一键冲突 (SQLState 23000, errorCode 1062): 末尾固定格式 ... for key '[<table>.]<name>'
    private static final Pattern MYSQL_UNIQUE_PATTERN = Pattern.compile(
            " for key '(?:[a-z0-9_]+\\.)?([a-z0-9_]+)'\\s*\\z",
            Pattern.CASE_INSENSITIVE
    );

    // MySQL CHECK 冲突 (errorCode 3819, SQLState HY000): 固定格式 Check constraint '<name>' is violated.
    private static final Pattern MYSQL_CHECK_PATTERN = Pattern.compile(
            "\\ACheck constraint '([a-z0-9_]+)' is violated\\.?\\s*\\z",
            Pattern.CASE_INSENSITIVE
    );

    // H2 文字列超长 (SQLState 22001, errorCode 22001): 开头固定格式 Value too long for column "<col> CHARACTER VARYING(<n>)"...
    private static final Pattern H2_VALUE_TOO_LONG_PATTERN = Pattern.compile(
            "\\AValue too long for column \"",
            Pattern.CASE_INSENSITIVE
    );

    // MySQL 文字列超长 (SQLState 22001, ER_DATA_TOO_LONG = 1406; 排除同样 SQLState=22001 但 errorCode=1264 的数值越界):
    // 固定格式 Data truncation: Data too long for column '<col>' at row <n>
    private static final Pattern MYSQL_DATA_TOO_LONG_PATTERN = Pattern.compile(
            "\\AData truncation: Data too long for column '[^']+' at row \\d+\\s*\\z",
            Pattern.CASE_INSENSITIVE
    );

    private DbConstraintClassifier() {
    }

    /**
     * 从 {@link SQLException} 链中提取违反的唯一键或 CHECK 约束名称（全小写）。
     * 外键冲突、语法错误、连接错误或无法从固定位置解析出名称的异常均返回 {@link Optional#empty()}。
     */
    public static Optional<String> extractConstraintName(SQLException ex) {
        SQLException cur = ex;
        while (cur != null) {
            Optional<String> extracted = extractSingle(cur);
            if (extracted.isPresent()) {
                return extracted;
            }
            cur = cur.getNextException();
        }
        return Optional.empty();
    }

    /**
     * 判断异常是否为数据库文字列超过列宽（H2 {@code 22001/22001}，MySQL {@code 22001/1406}）。
     * 严格要求厂商错误码与固定消息结构同时匹配，不把数值越界（如 MySQL {@code 22001/1264}）等其他异常归入此类。
     */
    public static boolean isValueTooLong(SQLException ex) {
        SQLException cur = ex;
        while (cur != null) {
            if (isSingleValueTooLong(cur)) {
                return true;
            }
            cur = cur.getNextException();
        }
        return false;
    }

    /**
     * 判断异常是否属于应报 {@code STORAGE_CONFLICT} 的 7 条定义内容约束冲突或文字列超过列宽。
     */
    public static boolean isStorageConflict(SQLException ex) {
        return isValueTooLong(ex)
                || extractConstraintName(ex)
                        .filter(STORAGE_CONFLICT_CONSTRAINTS::contains)
                        .isPresent();
    }

    private static boolean isSingleValueTooLong(SQLException ex) {
        String msg = ex.getMessage();
        if (msg == null || msg.isEmpty()) {
            return false;
        }
        String sqlState = ex.getSQLState();
        int errorCode = ex.getErrorCode();
        if (!"22001".equals(sqlState)) {
            return false;
        }
        if (errorCode == 22001) {
            return H2_VALUE_TOO_LONG_PATTERN.matcher(msg).find();
        }
        if (errorCode == 1406) {
            return MYSQL_DATA_TOO_LONG_PATTERN.matcher(msg).find();
        }
        return false;
    }

    private static Optional<String> extractSingle(SQLException ex) {
        String msg = ex.getMessage();
        if (msg == null || msg.isEmpty()) {
            return Optional.empty();
        }
        String sqlState = ex.getSQLState();
        int errorCode = ex.getErrorCode();

        // 1. H2 唯一键冲突
        if ("23505".equals(sqlState)) {
            Matcher m = H2_UNIQUE_PATTERN.matcher(msg);
            if (m.find()) {
                return Optional.of(m.group(1).toLowerCase(Locale.ROOT));
            }
            return Optional.empty();
        }

        // 2. MySQL 唯一键冲突 (ER_DUP_ENTRY = 1062)
        if ("23000".equals(sqlState) && errorCode == 1062) {
            Matcher m = MYSQL_UNIQUE_PATTERN.matcher(msg);
            if (m.find()) {
                return Optional.of(m.group(1).toLowerCase(Locale.ROOT));
            }
            return Optional.empty();
        }

        // 3. H2 CHECK 冲突
        if ("23513".equals(sqlState)) {
            Matcher m = H2_CHECK_PATTERN.matcher(msg);
            if (m.find()) {
                return Optional.of(m.group(1).toLowerCase(Locale.ROOT));
            }
            return Optional.empty();
        }

        // 4. MySQL CHECK 冲突 (ER_CHECK_CONSTRAINT_VIOLATED = 3819)
        if (errorCode == 3819) {
            Matcher m = MYSQL_CHECK_PATTERN.matcher(msg);
            if (m.find()) {
                return Optional.of(m.group(1).toLowerCase(Locale.ROOT));
            }
            return Optional.empty();
        }

        return Optional.empty();
    }
}
