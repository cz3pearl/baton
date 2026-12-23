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
 * 确定性全局标识生成器（规范一、1，五、2，五、12 G3，{@code docs/tests/README.md} 三、7（一）第 3 条与三、8）：
 * <ul>
 *   <li>在类级锁 {@code ALLOC_LOCK} 串行保护下执行两步独立 {@link PreparedStatement} 加锁当前读：先以锚点语句
 *       {@code SELECT id FROM run_ident ORDER BY id ASC LIMIT 1 FOR UPDATE} 使等待线程阻塞至持锁事务提交后才返回，
 *       再以独立语句 {@code SELECT seq, ident FROM run_ident ORDER BY seq ASC FOR UPDATE} 读取最新已提交全表行并按
 *       {@code max(seq) + 1} 单调递增生成 {@code r01..r09..r10..r100}；</li>
 *   <li>空表冷启动路径由 {@code ALLOC_LOCK} 阻止多个事务同时获取 MySQL InnoDB 空表间隙锁互锁死锁，并在首条锚点无行且
 *       H2 命中前序刚提交唯一键冲突时在锁内重跑一次两步加锁读取重算插入；</li>
 *   <li>遇到历史已占用标识时自动递增顺延跳过，绝不碰撞或复用（G3）；若后续写库异常导致事务回滚，同事务内的
 *       {@code run_ident} 写入一并撤销，不消耗标识。</li>
 * </ul>
 */
public final class RunIdentAllocator {

    public static final int MAX_IDENT_LENGTH = 32;
    public static final int MAX_ALLOCATE_COUNT = 100;

    private static final Object ALLOC_LOCK = new Object();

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
        return allocateInternalInTransaction(conn, count, usage);
    }

    /**
     * 无 {@link #MAX_ALLOCATE_COUNT} 上限的内部事务批量分配入口（供步骤 4.2 值类型列表或引用列表落地批量分配列表项标识复用）。
     */
    public static List<String> allocateUnboundedInTransaction(Connection conn, int count, IdentUsage usage)
            throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(usage, "usage");
        if (count < 1) {
            throw new LinkException(
                    LinkErrorCode.FORMAT_VALUE_INVALID,
                    "单次分配标识数量必须 >= 1: " + count
            );
        }
        return allocateInternalInTransaction(conn, count, usage);
    }

    private static List<String> allocateInternalInTransaction(Connection conn, int count, IdentUsage usage)
            throws SQLException {
        String insertSql = "INSERT INTO run_ident (seq, ident, allocated_for) VALUES (?, ?, ?)";
        synchronized (ALLOC_LOCK) {
            for (int attempt = 0; attempt < 2; attempt++) {
                boolean anchorFound = lockFirstRowAnchor(conn);
                ExistingIdentsSnapshot snapshot = loadSeqAndIdentsForUpdate(conn);
                List<CandidateIdent> candidates = computeCandidates(snapshot, count);

                List<String> allocated = new ArrayList<>(count);
                boolean retryColdStart = false;
                try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
                    for (int i = 0; i < candidates.size(); i++) {
                        CandidateIdent item = candidates.get(i);
                        try {
                            ps.setLong(1, item.seq());
                            ps.setString(2, item.ident());
                            ps.setString(3, usage.code());
                            ps.executeUpdate();
                        } catch (SQLException ex) {
                            if (!anchorFound && i == 0 && attempt == 0 && isRunIdentUniqueConflict(ex)) {
                                retryColdStart = true;
                                break;
                            }
                            if (DbConstraintClassifier.isValueTooLong(ex)) {
                                throw new LinkException(
                                        LinkErrorCode.STORAGE_CONFLICT,
                                        "全局标识超过列宽上限: " + item.ident(),
                                        ex
                                );
                            }
                            throw ex;
                        }
                        allocated.add(item.ident());
                    }
                }
                if (!retryColdStart) {
                    return List.copyOf(allocated);
                }
            }
            throw new IllegalStateException("空表冷启动并发分配 run_ident 重试后仍发生唯一键冲突");
        }
    }

    private static List<CandidateIdent> computeCandidates(ExistingIdentsSnapshot snapshot, int count) {
        long nextSeq = Math.addExact(snapshot.maxSeq(), 1L);
        Set<String> used = snapshot.usedIdents();
        List<CandidateIdent> candidates = new ArrayList<>(count);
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
                used.add(cand);
                candidates.add(new CandidateIdent(seqVal, cand));
                break;
            }
        }
        return candidates;
    }

    private static boolean lockFirstRowAnchor(Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM run_ident ORDER BY id ASC LIMIT 1 FOR UPDATE");
             ResultSet rs = ps.executeQuery()) {
            return rs.next();
        }
    }

    private static ExistingIdentsSnapshot loadSeqAndIdentsForUpdate(Connection conn) throws SQLException {
        long maxSeq = 0L;
        Set<String> used = new HashSet<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT seq, ident FROM run_ident ORDER BY seq ASC FOR UPDATE");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                long seq = rs.getLong(1);
                String ident = rs.getString(2);
                if (seq > maxSeq) {
                    maxSeq = seq;
                }
                used.add(ident);
            }
        }
        return new ExistingIdentsSnapshot(maxSeq, used);
    }

    private static boolean isRunIdentUniqueConflict(SQLException ex) {
        if (DbConstraintClassifier.extractConstraintName(ex)
                .filter(name -> name.startsWith("uk_run_ident_"))
                .isPresent()) {
            return true;
        }
        SQLException cur = ex;
        while (cur != null) {
            if ("23505".equals(cur.getSQLState())) {
                return true;
            }
            cur = cur.getNextException();
        }
        return false;
    }

    private record CandidateIdent(long seq, String ident) {
    }

    private record ExistingIdentsSnapshot(long maxSeq, Set<String> usedIdents) {
    }
}
