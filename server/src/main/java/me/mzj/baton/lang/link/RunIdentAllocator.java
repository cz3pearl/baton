package me.mzj.baton.lang.link;

import me.mzj.baton.lang.db.DbConstraintClassifier;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 确定性全局标识生成器（规范一、1，五、2，五、12 G3，{@code docs/tests/README.md} 三、7（一）第 3 条）：
 * <ul>
 *   <li>在同一写事务内按 {@code COALESCE(MAX(seq), 0) + 1} 单调递增生成 {@code r01..r09..r10..r100}；</li>
 *   <li>遇到历史已占用标识时自动递增顺延跳过，绝不碰撞或复用（G3）；</li>
 *   <li>若后续写库异常导致事务回滚，同事务内的 {@code run_ident} 写入一并撤销，不消耗标识。</li>
 * </ul>
 */
public final class RunIdentAllocator {

    public static final int MAX_IDENT_LENGTH = 32;
    public static final int MAX_ALLOCATE_COUNT = 100;

    private RunIdentAllocator() {
    }

    public static String formatCandidate(long seq) {
        if (seq < 1) {
            throw new IllegalArgumentException("全局标识序号必须 >= 1，实际为: " + seq);
        }
        return seq < 10 ? "r0" + seq : "r" + seq;
    }

    public static String allocateOneInTransaction(Connection conn, IdentUsage usage) throws SQLException {
        return allocateInTransaction(conn, 1, usage).get(0);
    }

    public static List<String> allocateInTransaction(Connection conn, int count, IdentUsage usage)
            throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(usage, "usage");
        if (count < 1 || count > MAX_ALLOCATE_COUNT) {
            throw new LinkException(
                    LinkErrorCode.FORMAT_VALUE_INVALID,
                    "单次分配标识数量必须在 1.." + MAX_ALLOCATE_COUNT + " 之间: " + count
            );
        }

        long maxSeq = queryMaxSeq(conn);
        Set<String> used = queryExistingIdents(conn);

        long nextSeq = maxSeq + 1;
        List<String> allocated = new ArrayList<>(count);
        String insertSql = "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
            for (int i = 0; i < count; i++) {
                while (true) {
                    long seqVal = nextSeq;
                    nextSeq = Math.addExact(nextSeq, 1L);
                    String cand = formatCandidate(seqVal);
                    if (used.contains(cand)) {
                        continue;
                    }
                    if (cand.length() > MAX_IDENT_LENGTH) {
                        throw new LinkException(
                                LinkErrorCode.STORAGE_CONFLICT,
                                "生成的全局标识超过 VARCHAR(" + MAX_IDENT_LENGTH + ") 列宽上限: " + cand
                        );
                    }
                    try {
                        ps.setLong(1, seqVal);
                        ps.setString(2, cand);
                        ps.setString(3, usage.code());
                        ps.executeUpdate();
                    } catch (SQLException ex) {
                        if (DbConstraintClassifier.isValueTooLong(ex)) {
                            throw new LinkException(
                                    LinkErrorCode.STORAGE_CONFLICT,
                                    "全局标识超过列宽上限: " + cand,
                                    ex
                            );
                        }
                        throw ex;
                    }
                    used.add(cand);
                    allocated.add(cand);
                    break;
                }
            }
        }
        return List.copyOf(allocated);
    }

    private static long queryMaxSeq(Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT COALESCE(MAX(seq), 0) FROM run_ident");
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                return 0L;
            }
            return rs.getLong(1);
        }
    }

    private static Set<String> queryExistingIdents(Connection conn) throws SQLException {
        Set<String> used = new HashSet<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT ident FROM run_ident");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                used.add(rs.getString(1));
            }
        }
        return used;
    }
}
