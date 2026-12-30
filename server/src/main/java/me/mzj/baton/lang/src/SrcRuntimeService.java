package me.mzj.baton.lang.src;

import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.lex.LexException;
import me.mzj.baton.lang.lex.MaterialPosition;
import me.mzj.baton.lang.link.RunIdentAllocator;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 步骤 4.1 素材文档与步骤 4.6 原文引文机械定位运行核心服务（纯 JDBC，零 Spring / 厂商驱动 / Web 层依赖）：
 * <ul>
 *   <li>{@link #registerDoc(String, String, String, String)}：校验词法与正文后，在写事务内对 {@code run_execution}
 *       行加 {@code FOR UPDATE} 排他锁串行校验替换链并连续分配 {@code src/d1, src/d2, ...}；</li>
 *   <li>{@link #readDoc(String, String)}：支持读取整份文档 {@code src/dN} 或 1-based Unicode 码点闭区间切片
 *       {@code src/dN/起~止}，通过双自 {@code LEFT JOIN} 还原 {@code replaces_doc} 与 {@code replaced_by}；</li>
 *   <li>{@link #listDocs(String)}：按 {@code doc_no ASC} 查询本执行已登记文档摘要（不查询 {@code content} 大字段）；</li>
 *   <li>{@link #updateDoc(String, String, String)} 与 {@link #deleteDoc(String, String)}：完成词法与存在性核对后
 *       恒抛 {@link SrcErrorCode#MATERIAL_DOC_IMMUTABLE}，全程只对 {@code run_material_doc} 执行 {@code INSERT} 与 {@code SELECT}（R4、R7）；</li>
 *   <li>{@link #locateQuote(String, List, String)}：在单次只读事务内全量核对 {@code scope} 文档存在性与码点上界，
 *       按 1-based Unicode 码点以步长 {@code 1} 独立扫描精确命中并按绝对位置去重，唯一命中返回 {@code src/dN/起~止}。</li>
 * </ul>
 */
public final class SrcRuntimeService {

    private static final DateTimeFormatter STORED_DATETIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    private static final String SELECT_DOC_CONTENT_FOR_LOCATE_SQL = """
            SELECT doc_no,
                   content,
                   char_count
            FROM run_material_doc
            WHERE execution_id = ? AND doc_no = ?
            """;

    private static final String SELECT_SINGLE_DOC_SQL = """
            SELECT d.doc_no,
                   d.source_kind,
                   d.content,
                   d.char_count,
                   older.doc_no AS replaces_doc_no,
                   newer.doc_no AS replaced_by_no
            FROM run_material_doc d
            LEFT JOIN run_material_doc older ON older.id = d.replaces_doc_id
            LEFT JOIN run_material_doc newer ON newer.replaces_doc_id = d.id
            WHERE d.execution_id = ? AND d.doc_no = ?
            """;

    private static final String SELECT_LIST_DOCS_SQL = """
            SELECT d.doc_no,
                   d.source_kind,
                   d.char_count,
                   older.doc_no AS replaces_doc_no,
                   newer.doc_no AS replaced_by_no
            FROM run_material_doc d
            LEFT JOIN run_material_doc older ON older.id = d.replaces_doc_id
            LEFT JOIN run_material_doc newer ON newer.replaces_doc_id = d.id
            WHERE d.execution_id = ?
            ORDER BY d.doc_no ASC
            """;

    private static final String SELECT_ALL_DOCS_ORDERED_SQL = """
            SELECT e.ident AS execution_ident,
                   d.doc_no,
                   d.source_kind,
                   d.char_count,
                   older.doc_no AS replaces_doc_no,
                   newer.doc_no AS replaced_by_no,
                   d.content
            FROM run_material_doc d
            JOIN run_execution e ON e.id = d.execution_id
            LEFT JOIN run_material_doc older ON older.id = d.replaces_doc_id
            LEFT JOIN run_material_doc newer ON newer.replaces_doc_id = d.id
            ORDER BY e.id ASC, d.doc_no ASC
            """;

    private static final String SELECT_EXECUTION_DOCS_ORDERED_SQL = """
            SELECT d.doc_no,
                   d.source_kind,
                   d.char_count,
                   older.doc_no AS replaces_doc_no,
                   newer.doc_no AS replaced_by_no,
                   d.created_at,
                   d.content
            FROM run_material_doc d
            LEFT JOIN run_material_doc older ON older.id = d.replaces_doc_id
            LEFT JOIN run_material_doc newer ON newer.replaces_doc_id = d.id
            WHERE d.execution_id = ?
            ORDER BY d.doc_no ASC
            """;

    /**
     * 单次执行内素材文档只读运行态快照（含库表字面登记时间 {@code created_at} 与原文 {@code content}，
     * 供运行态视图同连接聚合查询，保持既有 {@link MaterialDocRecord} 与 {@code SrcStateExporter} 不变）。
     */
    public record ExecutionMaterialDocSnapshot(
            String doc,
            int docNo,
            MaterialSourceKind source,
            int charCount,
            String replacesDoc,
            String replacedBy,
            String createdAt,
            String content
    ) {
        public ExecutionMaterialDocSnapshot {
            Objects.requireNonNull(doc, "doc");
            if (docNo < 1) {
                throw new IllegalArgumentException("docNo 必须 >= 1: " + docNo);
            }
            Objects.requireNonNull(source, "source");
            if (charCount < 1) {
                throw new IllegalArgumentException("charCount 必须 >= 1: " + charCount);
            }
            Objects.requireNonNull(createdAt, "createdAt");
            Objects.requireNonNull(content, "content");
        }
    }

    private final DataSource dataSource;

    public SrcRuntimeService(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
    }

    public MaterialDocRecord registerDoc(
            String executionId,
            String sourceLabel,
            String content,
            String replacesDoc
    ) {
        ValidatedRegisterDocInput parsed = validateRegisterDocLayer2(executionId, sourceLabel, content, replacesDoc);

        // 第 3 层：① 执行存在 -> ② 替换规则 -> ③ 连续编号写入
        if (executionId.length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
            throw new SrcException(SrcErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }

        return JdbcTransactions.write(dataSource, conn -> {
            Long executionRowId = findExecutionRowIdForUpdate(conn, executionId);
            if (executionRowId == null) {
                throw new SrcException(SrcErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
            }
            return executeRegisterDocLocked(conn, executionRowId, executionId, content, parsed);
        });
    }

    /**
     * 在已按主键排他锁定所属 {@code run_execution} 的同一写事务连接上登记新素材文档，按当前最大 {@code doc_no + 1} 连续编号（同事务后续立即可见）。
     */
    public MaterialDocRecord registerDocOnConnection(
            Connection conn,
            long lockedExecutionRowId,
            String executionId,
            String sourceLabel,
            String content,
            String replacesDoc
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        ValidatedRegisterDocInput parsed = validateRegisterDocLayer2(executionId, sourceLabel, content, replacesDoc);

        if (executionId.length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
            throw new SrcException(SrcErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }
        String actualIdent = findExecutionIdentById(conn, lockedExecutionRowId);
        if (actualIdent == null || !actualIdent.equals(executionId)) {
            throw new SrcException(SrcErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }
        return executeRegisterDocLocked(conn, lockedExecutionRowId, executionId, content, parsed);
    }

    private record ValidatedRegisterDocInput(
            MaterialSourceKind sourceKind,
            String rawReplacesDoc,
            Integer replacesDocNo,
            int charCount
    ) {
    }

    private static ValidatedRegisterDocInput validateRegisterDocLayer2(
            String executionId,
            String sourceLabel,
            String content,
            String replacesDoc
    ) {
        // 第 2 层：① execution_id -> ② source -> ③ replaces_doc -> ④ content
        validateExecutionIdLexical(executionId);
        MaterialSourceKind sourceKind = MaterialSourceKind.tryFromLabel(sourceLabel)
                .orElseThrow(() -> new SrcException(
                        SrcErrorCode.FORMAT_VALUE_INVALID,
                        "素材文档来源取值不合法: " + sourceLabel
                ));
        Integer replacesDocNo = replacesDoc != null ? parseWholeDocNo(replacesDoc) : null;
        int charCount = validateAndCountCodePoints(content);
        return new ValidatedRegisterDocInput(sourceKind, replacesDoc, replacesDocNo, charCount);
    }

    private static MaterialDocRecord executeRegisterDocLocked(
            Connection conn,
            long executionRowId,
            String executionId,
            String content,
            ValidatedRegisterDocInput parsed
    ) throws SQLException {
        MaterialSourceKind sourceKind = parsed.sourceKind();
        Integer replacesDocNo = parsed.replacesDocNo();
        int charCount = parsed.charCount();

        Long replacesDocRowId = null;
        String canonicalReplacesDoc = null;
        if (replacesDocNo != null) {
            if (sourceKind == MaterialSourceKind.USER_SUPPLEMENT) {
                throw new SrcException(
                        SrcErrorCode.MATERIAL_REPLACE_INVALID,
                        "用户补充文档不能替换既有文档: " + parsed.rawReplacesDoc()
                );
            }
            ReplaceTargetRow target = findReplaceTarget(conn, executionRowId, replacesDocNo);
            if (target == null) {
                throw new SrcException(
                        SrcErrorCode.MATERIAL_DOC_NOT_FOUND,
                        "本执行中未找到待替换文档: src/d" + replacesDocNo
                );
            }
            if (target.sourceKind() != MaterialSourceKind.RAW_DATA || target.alreadyReplaced()) {
                throw new SrcException(
                        SrcErrorCode.MATERIAL_REPLACE_INVALID,
                        "待替换文档必须为尚未被替换过的原始数据: src/d" + replacesDocNo
                );
            }
            replacesDocRowId = target.rowId();
            canonicalReplacesDoc = "src/d" + replacesDocNo;
        }

        int maxDocNo = queryMaxDocNo(conn, executionRowId);
        if (maxDocNo >= Integer.MAX_VALUE) {
            throw new IllegalStateException("执行内素材文档序号已达 32 位整数上限: " + executionId);
        }
        int nextDocNo = maxDocNo + 1;

        String insertSql = """
                INSERT INTO run_material_doc (
                    execution_id, doc_no, source_kind, content, char_count, replaces_doc_id
                ) VALUES (?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
            ps.setLong(1, executionRowId);
            ps.setInt(2, nextDocNo);
            ps.setString(3, sourceKind.code());
            ps.setString(4, content);
            ps.setInt(5, charCount);
            if (replacesDocRowId != null) {
                ps.setLong(6, replacesDocRowId);
            } else {
                ps.setNull(6, Types.BIGINT);
            }
            ps.executeUpdate();
        }

        return new MaterialDocRecord(
                executionId,
                "src/d" + nextDocNo,
                nextDocNo,
                sourceKind,
                charCount,
                canonicalReplacesDoc,
                null,
                content
        );
    }

    public MaterialReadResult readDoc(String executionId, String position) {
        // 第 2 层：① execution_id -> ② position
        validateExecutionIdLexical(executionId);
        MaterialPosition mp = parseMaterialPosition(position);

        // 第 3 层：① 执行存在 -> ② 文档存在 -> ③ 码点范围边界与截取
        if (executionId.length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
            throw new SrcException(SrcErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }

        return JdbcTransactions.read(dataSource, conn -> {
            Long executionRowId = findExecutionRowId(conn, executionId);
            if (executionRowId == null) {
                throw new SrcException(SrcErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
            }
            return executeReadDocOnConnection(conn, executionRowId, mp);
        });
    }

    /**
     * 在既有事务连接上读取整份素材文档或 1-based Unicode 码点闭区间切片（与 {@link #readDoc(String, String)} 共用底层逻辑）。
     */
    public MaterialReadResult readDocOnConnection(
            Connection conn,
            long executionRowId,
            String executionId,
            String position
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        validateExecutionIdLexical(executionId);
        MaterialPosition mp = parseMaterialPosition(position);

        if (executionId.length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
            throw new SrcException(SrcErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }
        String actualIdent = findExecutionIdentById(conn, executionRowId);
        if (actualIdent == null || !actualIdent.equals(executionId)) {
            throw new SrcException(SrcErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }
        return executeReadDocOnConnection(conn, executionRowId, mp);
    }

    private static MaterialReadResult executeReadDocOnConnection(
            Connection conn,
            long executionRowId,
            MaterialPosition mp
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_SINGLE_DOC_SQL)) {
            ps.setLong(1, executionRowId);
            ps.setInt(2, mp.doc());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new SrcException(
                            SrcErrorCode.MATERIAL_DOC_NOT_FOUND,
                            "本执行中未找到素材文档: src/d" + mp.doc()
                    );
                }
                int docNo = rs.getInt("doc_no");
                MaterialSourceKind sourceKind = MaterialSourceKind.fromCode(rs.getString("source_kind"));
                String content = rs.getString("content");
                int charCount = rs.getInt("char_count");
                String replacesDoc = formatOptionalDocNo(rs, "replaces_doc_no");
                String replacedBy = formatOptionalDocNo(rs, "replaced_by_no");
                String docLabel = "src/d" + docNo;

                if (mp.hasRange()) {
                    int start = mp.start();
                    int end = mp.end();
                    if (end > charCount) {
                        throw new SrcException(
                                SrcErrorCode.MATERIAL_RANGE_OUT_OF_BOUNDS,
                                "素材读取范围越界: " + mp.format() + " (charCount=" + charCount + ")"
                        );
                    }
                    String sliceText = sliceByCodePoints(content, start, end);
                    int sliceLen = end - start + 1;
                    return new MaterialReadResult(
                            docLabel,
                            mp.format(),
                            sourceKind,
                            charCount,
                            start,
                            end,
                            sliceLen,
                            replacesDoc,
                            replacedBy,
                            sliceText
                    );
                }

                return new MaterialReadResult(
                        docLabel,
                        mp.format(),
                        sourceKind,
                        charCount,
                        null,
                        null,
                        null,
                        replacesDoc,
                        replacedBy,
                        content
                );
            }
        }
    }

    public List<MaterialDocSummary> listDocs(String executionId) {
        // 第 2 层：execution_id
        validateExecutionIdLexical(executionId);

        // 第 3 层：执行存在性检查 + 有序摘要查询（不读取 content 大字段）
        if (executionId.length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
            throw new SrcException(SrcErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }

        return JdbcTransactions.read(dataSource, conn -> {
            Long executionRowId = findExecutionRowId(conn, executionId);
            if (executionRowId == null) {
                throw new SrcException(SrcErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
            }

            List<MaterialDocSummary> list = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(SELECT_LIST_DOCS_SQL)) {
                ps.setLong(1, executionRowId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        int docNo = rs.getInt("doc_no");
                        MaterialSourceKind sourceKind = MaterialSourceKind.fromCode(rs.getString("source_kind"));
                        int charCount = rs.getInt("char_count");
                        String replacesDoc = formatOptionalDocNo(rs, "replaces_doc_no");
                        String replacedBy = formatOptionalDocNo(rs, "replaced_by_no");
                        list.add(new MaterialDocSummary(
                                "src/d" + docNo,
                                docNo,
                                sourceKind,
                                charCount,
                                replacesDoc,
                                replacedBy
                        ));
                    }
                }
            }
            return List.copyOf(list);
        });
    }

    public void updateDoc(String executionId, String doc, String content) {
        // 第 2 层：① execution_id -> ② doc（整份位置） -> ③ content
        validateExecutionIdLexical(executionId);
        int docNo = parseWholeDocNo(doc);
        validateAndCountCodePoints(content);

        // 第 3 层：① 执行存在 -> ② 文档存在 -> ③ 恒拒绝修改（R4）
        verifyExistingDocThenRejectImmutable(executionId, docNo, "素材文档登记后永不修改: src/d" + docNo);
    }

    public void deleteDoc(String executionId, String doc) {
        // 第 2 层：① execution_id -> ② doc（整份位置）
        validateExecutionIdLexical(executionId);
        int docNo = parseWholeDocNo(doc);

        // 第 3 层：① 执行存在 -> ② 文档存在 -> ③ 恒拒绝删除（R4、R7）
        verifyExistingDocThenRejectImmutable(executionId, docNo, "素材文档登记后永不删除: src/d" + docNo);
    }

    public QuoteLocationResult locateQuote(String executionId, List<String> scope, String quote) {
        ValidatedLocateQuoteInput parsed = validateLocateQuoteLayer2(executionId, scope, quote);

        // 第 3 层：① 执行存在 -> ② 全量 scope 文档存在性与码点范围上界 -> ③ 步长 1 独立片段码点扫描并按绝对位置三元组去重
        if (executionId.length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
            throw new SrcException(SrcErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }

        return JdbcTransactions.read(dataSource, conn -> {
            Long executionRowId = findExecutionRowId(conn, executionId);
            if (executionRowId == null) {
                throw new SrcException(SrcErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
            }
            return executeLocateQuoteOnConnection(
                    conn,
                    executionRowId,
                    parsed.parsedScope(),
                    quote,
                    parsed.quoteCodePoints()
            );
        });
    }

    /**
     * 在既有事务连接上对给定素材范围执行原文引文唯一机械定位（与 {@link #locateQuote(String, List, String)} 共用底层逻辑）。
     */
    public QuoteLocationResult locateQuoteOnConnection(
            Connection conn,
            long executionRowId,
            String executionId,
            List<String> scope,
            String quote
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        ValidatedLocateQuoteInput parsed = validateLocateQuoteLayer2(executionId, scope, quote);

        if (executionId.length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
            throw new SrcException(SrcErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }
        String actualIdent = findExecutionIdentById(conn, executionRowId);
        if (actualIdent == null || !actualIdent.equals(executionId)) {
            throw new SrcException(SrcErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }
        return executeLocateQuoteOnConnection(
                conn,
                executionRowId,
                parsed.parsedScope(),
                quote,
                parsed.quoteCodePoints()
        );
    }

    /**
     * 在既有事务连接上按 {@code scope} 顺序执行原文引文全量机械扫描，按 {@code (docNo, absStart, absEnd)} 保序去重返回全部命中位置
     *（与 {@link #locateQuoteOnConnection(Connection, long, String, List, String)} 共用底层码点扫描器；0 处命中抛
     * {@link SrcErrorCode#QUOTE_NOT_FOUND}，多处命中原样返回供回查核验 ① 判定“不唯一”）。
     */
    public List<QuoteLocationResult> locateAllQuotesOnConnection(
            Connection conn,
            long executionRowId,
            String executionId,
            List<String> scope,
            String quote
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        ValidatedLocateQuoteInput parsed = validateLocateQuoteLayer2(executionId, scope, quote);

        if (executionId.length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
            throw new SrcException(SrcErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }
        String actualIdent = findExecutionIdentById(conn, executionRowId);
        if (actualIdent == null || !actualIdent.equals(executionId)) {
            throw new SrcException(SrcErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }
        return executeLocateAllQuotesOnConnection(
                conn,
                executionRowId,
                parsed.parsedScope(),
                quote,
                parsed.quoteCodePoints()
        );
    }

    private record ValidatedLocateQuoteInput(
            List<MaterialPosition> parsedScope,
            int[] quoteCodePoints
    ) {
    }

    private static ValidatedLocateQuoteInput validateLocateQuoteLayer2(
            String executionId,
            List<String> scope,
            String quote
    ) {
        // 第 2 层：① execution_id -> ② scope -> ③ quote
        validateExecutionIdLexical(executionId);
        if (scope == null || scope.isEmpty()) {
            throw new SrcException(
                    SrcErrorCode.FORMAT_STRUCTURE_INVALID,
                    "定位范围 scope 必须是非空素材位置列表"
            );
        }
        List<MaterialPosition> parsedScope = new ArrayList<>(scope.size());
        for (int i = 0; i < scope.size(); i++) {
            parsedScope.add(parseMaterialPosition(scope.get(i)));
        }
        if (quote == null || quote.isEmpty() || quote.indexOf('\0') >= 0) {
            throw new SrcException(
                    SrcErrorCode.QUOTE_INVALID,
                    "原文引文 quote 必须为长度 >= 1 且不含 NUL 字符的字符串"
            );
        }
        return new ValidatedLocateQuoteInput(parsedScope, quote.codePoints().toArray());
    }

    private static QuoteLocationResult executeLocateQuoteOnConnection(
            Connection conn,
            long executionRowId,
            List<MaterialPosition> parsedScope,
            String quote,
            int[] quoteCodePoints
    ) throws SQLException {
        List<QuoteLocationResult> results = executeLocateAllQuotesOnConnection(
                conn,
                executionRowId,
                parsedScope,
                quote,
                quoteCodePoints
        );
        if (results.size() >= 2) {
            throw new SrcException(
                    SrcErrorCode.QUOTE_AMBIGUOUS,
                    "原文引文在给定素材范围内命中多处 (" + results.size() + " 处)，位置不唯一"
            );
        }
        return results.get(0);
    }

    private static List<QuoteLocationResult> executeLocateAllQuotesOnConnection(
            Connection conn,
            long executionRowId,
            List<MaterialPosition> parsedScope,
            String quote,
            int[] quoteCodePoints
    ) throws SQLException {
        Map<Integer, LoadedMaterialDoc> docCache = new HashMap<>();
        List<ResolvedSegment> resolvedSegments = new ArrayList<>(parsedScope.size());
        for (MaterialPosition mp : parsedScope) {
            LoadedMaterialDoc loadedDoc = docCache.get(mp.doc());
            if (loadedDoc == null) {
                loadedDoc = loadMaterialDocForLocate(conn, executionRowId, mp.doc());
                docCache.put(mp.doc(), loadedDoc);
            }
            if (mp.hasRange() && mp.end() > loadedDoc.charCount()) {
                throw new SrcException(
                        SrcErrorCode.MATERIAL_RANGE_OUT_OF_BOUNDS,
                        "素材定位范围越界: " + mp.format() + " (charCount=" + loadedDoc.charCount() + ")"
                );
            }
            int segStart = mp.hasRange() ? mp.start() : 1;
            int segEnd = mp.hasRange() ? mp.end() : loadedDoc.charCount();
            resolvedSegments.add(new ResolvedSegment(loadedDoc, segStart, segEnd));
        }

        Set<AbsoluteHit> hits = new LinkedHashSet<>();
        int qLen = quoteCodePoints.length;
        for (ResolvedSegment seg : resolvedSegments) {
            int segLen = (seg.segEnd() - seg.segStart()) + 1;
            if (qLen > segLen) {
                continue;
            }
            int[] docCodePoints = seg.doc().codePoints();
            int baseIndex = seg.segStart() - 1;
            int maxRelOffset = segLen - qLen;
            for (int relOffset = 0; relOffset <= maxRelOffset; relOffset++) {
                int from = baseIndex + relOffset;
                if (Arrays.equals(docCodePoints, from, from + qLen, quoteCodePoints, 0, qLen)) {
                    int absStart = seg.segStart() + relOffset;
                    int absEnd = absStart + qLen - 1;
                    hits.add(new AbsoluteHit(seg.doc().docNo(), absStart, absEnd));
                }
            }
        }

        if (hits.isEmpty()) {
            throw new SrcException(SrcErrorCode.QUOTE_NOT_FOUND, "在给定素材范围内未找到原文引文");
        }

        List<QuoteLocationResult> results = new ArrayList<>(hits.size());
        for (AbsoluteHit hit : hits) {
            String docLabel = "src/d" + hit.docNo();
            String posLabel = docLabel + "/" + hit.absStart() + "~" + hit.absEnd();
            results.add(new QuoteLocationResult(posLabel, docLabel, hit.absStart(), hit.absEnd(), quote));
        }
        return List.copyOf(results);
    }

    public static int parseWholeDocNo(String text) {
        MaterialPosition mp = parseMaterialPosition(text);
        if (mp.hasRange()) {
            throw new SrcException(
                    SrcErrorCode.MATERIAL_POSITION_INVALID,
                    "期望整份文档位置 src/dN，不允许带字符起止片段: " + text
            );
        }
        return mp.doc();
    }

    public static int validateAndCountCodePoints(String content) {
        if (content == null || content.isEmpty()) {
            throw new SrcException(SrcErrorCode.MATERIAL_CONTENT_EMPTY, "素材文档正文不能为空");
        }
        if (content.indexOf('\0') >= 0) {
            throw new SrcException(SrcErrorCode.MATERIAL_CONTENT_EMPTY, "素材文档正文不能包含 NUL 字符");
        }
        if (!LexChars.hasNonWhiteSpace(content)) {
            throw new SrcException(SrcErrorCode.MATERIAL_CONTENT_EMPTY, "素材文档正文不能只含空白字符");
        }
        int charCount = content.codePointCount(0, content.length());
        if (charCount < 1) {
            throw new SrcException(SrcErrorCode.MATERIAL_CONTENT_EMPTY, "素材文档正文码点数不能少于 1");
        }
        return charCount;
    }

    public static String sliceByCodePoints(String content, int start, int end) {
        Objects.requireNonNull(content, "content");
        if (start < 1 || end < start) {
            throw new IllegalArgumentException("非法的 1-based 码点闭区间: " + start + "~" + end);
        }
        int sliceLength = end - start + 1;
        try {
            int beginUtf16 = content.offsetByCodePoints(0, start - 1);
            int endUtf16 = content.offsetByCodePoints(beginUtf16, sliceLength);
            return content.substring(beginUtf16, endUtf16);
        } catch (IndexOutOfBoundsException ex) {
            throw new SrcException(
                    SrcErrorCode.MATERIAL_RANGE_OUT_OF_BOUNDS,
                    "素材码点切片超出文档长度: " + start + "~" + end,
                    ex
            );
        }
    }

    public static List<MaterialDocRecord> queryAllMaterialDocsOrdered(Connection conn) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        List<MaterialDocRecord> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(SELECT_ALL_DOCS_ORDERED_SQL);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String executionIdent = rs.getString("execution_ident");
                int docNo = rs.getInt("doc_no");
                MaterialSourceKind sourceKind = MaterialSourceKind.fromCode(rs.getString("source_kind"));
                int charCount = rs.getInt("char_count");
                String replacesDoc = formatOptionalDocNo(rs, "replaces_doc_no");
                String replacedBy = formatOptionalDocNo(rs, "replaced_by_no");
                String content = rs.getString("content");
                list.add(new MaterialDocRecord(
                        executionIdent,
                        "src/d" + docNo,
                        docNo,
                        sourceKind,
                        charCount,
                        replacesDoc,
                        replacedBy,
                        content
                ));
            }
        }
        return List.copyOf(list);
    }

    /**
     * 在同一数据库连接上按 {@code doc_no ASC} 查询指定执行的全部素材文档快照
     * （同源复用 {@code run_material_doc} 双自 {@code LEFT JOIN} 还原 {@code replaces_doc} 与 {@code replaced_by}，
     * {@code created_at} 以 {@link LocalDateTime} 原样截断到秒格式化为 {@code "yyyy-MM-dd'T'HH:mm:ss"}）。
     */
    public static List<ExecutionMaterialDocSnapshot> queryMaterialDocsOfExecutionOrdered(
            Connection conn,
            long execRowId
    ) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        List<ExecutionMaterialDocSnapshot> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(SELECT_EXECUTION_DOCS_ORDERED_SQL)) {
            ps.setLong(1, execRowId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    int docNo = rs.getInt("doc_no");
                    MaterialSourceKind sourceKind = MaterialSourceKind.fromCode(rs.getString("source_kind"));
                    int charCount = rs.getInt("char_count");
                    String replacesDoc = formatOptionalDocNo(rs, "replaces_doc_no");
                    String replacedBy = formatOptionalDocNo(rs, "replaced_by_no");
                    LocalDateTime rawCreatedAt = rs.getObject("created_at", LocalDateTime.class);
                    if (rawCreatedAt == null) {
                        throw new IllegalStateException("run_material_doc.created_at 不能为空: doc_no=" + docNo);
                    }
                    String createdAt = rawCreatedAt.truncatedTo(ChronoUnit.SECONDS).format(STORED_DATETIME_FMT);
                    String content = rs.getString("content");
                    list.add(new ExecutionMaterialDocSnapshot(
                            "src/d" + docNo,
                            docNo,
                            sourceKind,
                            charCount,
                            replacesDoc,
                            replacedBy,
                            createdAt,
                            content
                    ));
                }
            }
        }
        return List.copyOf(list);
    }

    private void verifyExistingDocThenRejectImmutable(String executionId, int docNo, String immutableMessage) {
        if (executionId.length() > RunIdentAllocator.MAX_IDENT_LENGTH) {
            throw new SrcException(SrcErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
        }
        JdbcTransactions.read(dataSource, conn -> {
            Long executionRowId = findExecutionRowId(conn, executionId);
            if (executionRowId == null) {
                throw new SrcException(SrcErrorCode.EXECUTION_NOT_FOUND, "未找到执行记录: " + executionId);
            }
            if (!existsMaterialDoc(conn, executionRowId, docNo)) {
                throw new SrcException(
                        SrcErrorCode.MATERIAL_DOC_NOT_FOUND,
                        "本执行中未找到素材文档: src/d" + docNo
                );
            }
            throw new SrcException(SrcErrorCode.MATERIAL_DOC_IMMUTABLE, immutableMessage);
        });
    }

    private static void validateExecutionIdLexical(String executionId) {
        if (executionId == null || !LexChars.isInstanceId(executionId)) {
            throw new SrcException(SrcErrorCode.EXECUTION_ID_INVALID, "执行标识词法不合法: " + executionId);
        }
    }

    private static MaterialPosition parseMaterialPosition(String position) {
        if (position == null) {
            throw new SrcException(SrcErrorCode.MATERIAL_POSITION_INVALID, "素材位置不能为空");
        }
        try {
            return MaterialPosition.parse(position);
        } catch (LexException ex) {
            throw new SrcException(
                    SrcErrorCode.MATERIAL_POSITION_INVALID,
                    "素材位置词法不合法: " + position,
                    ex
            );
        }
    }

    private static String findExecutionIdentById(Connection conn, long executionRowId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT ident FROM run_execution WHERE id = ?")) {
            ps.setLong(1, executionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return rs.getString(1);
            }
        }
    }

    private static Long findExecutionRowId(Connection conn, String executionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM run_execution WHERE ident = ?")) {
            ps.setString(1, executionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return rs.getLong(1);
            }
        }
    }

    private static Long findExecutionRowIdForUpdate(Connection conn, String executionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM run_execution WHERE ident = ? FOR UPDATE")) {
            ps.setString(1, executionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return rs.getLong(1);
            }
        }
    }

    private static boolean existsMaterialDoc(Connection conn, long executionRowId, int docNo) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM run_material_doc WHERE execution_id = ? AND doc_no = ?")) {
            ps.setLong(1, executionRowId);
            ps.setInt(2, docNo);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static int queryMaxDocNo(Connection conn, long executionRowId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COALESCE(MAX(doc_no), 0) FROM run_material_doc WHERE execution_id = ?")) {
            ps.setLong(1, executionRowId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return 0;
                }
                return rs.getInt(1);
            }
        }
    }

    private record ReplaceTargetRow(long rowId, MaterialSourceKind sourceKind, boolean alreadyReplaced) {
    }

    private static ReplaceTargetRow findReplaceTarget(Connection conn, long executionRowId, int docNo)
            throws SQLException {
        String sql = """
                SELECT d.id, d.source_kind, newer.id AS newer_id
                FROM run_material_doc d
                LEFT JOIN run_material_doc newer ON newer.replaces_doc_id = d.id
                WHERE d.execution_id = ? AND d.doc_no = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, executionRowId);
            ps.setInt(2, docNo);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                long rowId = rs.getLong("id");
                MaterialSourceKind sourceKind = MaterialSourceKind.fromCode(rs.getString("source_kind"));
                rs.getLong("newer_id");
                boolean alreadyReplaced = !rs.wasNull();
                return new ReplaceTargetRow(rowId, sourceKind, alreadyReplaced);
            }
        }
    }

    private record LoadedMaterialDoc(int docNo, int charCount, int[] codePoints) {
    }

    private record ResolvedSegment(LoadedMaterialDoc doc, int segStart, int segEnd) {
    }

    private record AbsoluteHit(int docNo, int absStart, int absEnd) {
    }

    private static LoadedMaterialDoc loadMaterialDocForLocate(
            Connection conn,
            long executionRowId,
            int targetDocNo
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_DOC_CONTENT_FOR_LOCATE_SQL)) {
            ps.setLong(1, executionRowId);
            ps.setInt(2, targetDocNo);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new SrcException(
                            SrcErrorCode.MATERIAL_DOC_NOT_FOUND,
                            "本执行中未找到素材文档: src/d" + targetDocNo
                    );
                }
                int docNo = rs.getInt("doc_no");
                String content = rs.getString("content");
                int charCount = rs.getInt("char_count");
                int[] codePoints = content.codePoints().toArray();
                if (codePoints.length != charCount) {
                    throw new IllegalStateException(
                            "素材文档 src/d" + docNo + " 存储 char_count (" + charCount
                                    + ") 与实际 Unicode 码点数 (" + codePoints.length + ") 不一致"
                    );
                }
                return new LoadedMaterialDoc(docNo, charCount, codePoints);
            }
        }
    }

    private static String formatOptionalDocNo(ResultSet rs, String column) throws SQLException {
        int val = rs.getInt(column);
        return rs.wasNull() ? null : "src/d" + val;
    }
}
