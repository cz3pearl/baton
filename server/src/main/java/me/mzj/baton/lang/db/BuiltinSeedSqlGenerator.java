package me.mzj.baton.lang.db;

import me.mzj.baton.lang.db.TypeLibraryKeys.DbTypeRef;
import me.mzj.baton.lang.db.TypeLibraryKeys.DesignKey;
import me.mzj.baton.lang.db.TypeLibraryKeys.FieldArgKey;
import me.mzj.baton.lang.db.TypeLibraryKeys.FieldCheckKey;
import me.mzj.baton.lang.db.TypeLibraryKeys.FieldKey;
import me.mzj.baton.lang.db.TypeLibraryKeys.LiteralOwner;
import me.mzj.baton.lang.db.TypeLibraryKeys.ParamKey;
import me.mzj.baton.lang.db.TypeLibraryKeys.TypeCheckKey;
import me.mzj.baton.lang.db.TypeLibraryKeys.TypeDefKey;
import me.mzj.baton.lang.db.TypeLibraryKeys.TypeVersionKey;
import me.mzj.baton.lang.db.TypeLibraryRows.DeferredFieldRefUpdate;
import me.mzj.baton.lang.db.TypeLibraryRows.DesignRow;
import me.mzj.baton.lang.db.TypeLibraryRows.FieldArgRow;
import me.mzj.baton.lang.db.TypeLibraryRows.FieldCheckRow;
import me.mzj.baton.lang.db.TypeLibraryRows.FieldRow;
import me.mzj.baton.lang.db.TypeLibraryRows.LiteralRefRow;
import me.mzj.baton.lang.db.TypeLibraryRows.MappedRowBatch;
import me.mzj.baton.lang.db.TypeLibraryRows.ParamRow;
import me.mzj.baton.lang.db.TypeLibraryRows.TypeCheckRow;
import me.mzj.baton.lang.db.TypeLibraryRows.TypeDefRow;
import me.mzj.baton.lang.db.TypeLibraryRows.TypeVersionRow;
import me.mzj.baton.lang.db.TypeLibraryRows.VersionCauseRow;
import me.mzj.baton.lang.db.TypeLibraryRows.VersionChildrenRows;
import me.mzj.baton.lang.lex.LexChars;
import me.mzj.baton.lang.model.TypePackage;
import me.mzj.baton.lang.model.TypePackageReader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/**
 * 内置类型种子迁移 SQL 机械生成器（计划第 2.1 步）：
 * <ul>
 *   <li>用 1.3 的 {@link TypePackageReader#read(byte[])} 读取 {@code docs/design/types/builtin.json}；</li>
 *   <li>经唯一映射层 {@link TypeLibraryRowMapper#mapBuiltinPackage(TypePackage)} 得到固定顺序的表行批次；</li>
 *   <li>输出不写死自增主键 {@code id}、外键一律按唯一键子查询取得的标准 SQL，兼容 MySQL、H2 与 SQLite；</li>
 *   <li>字符串字面量中的单引号转义为两个单引号；遇到反斜杠或控制字符时直接抛出异常退出，不写出任何文件。</li>
 * </ul>
 */
public final class BuiltinSeedSqlGenerator {

    public static final String DEFAULT_BUILTIN_REL = "docs/design/types/builtin.json";
    public static final String DEFAULT_SEED_SQL_REL =
            "server/src/main/resources/db/migration/V6__type_library_builtin_seed.sql";

    private BuiltinSeedSqlGenerator() {
    }

    public static void main(String[] args) throws IOException {
        Path builtinPath;
        Path outputSqlPath;
        if (args.length == 0) {
            Path repoRoot = locateRepoRoot();
            builtinPath = repoRoot.resolve(DEFAULT_BUILTIN_REL);
            outputSqlPath = repoRoot.resolve(DEFAULT_SEED_SQL_REL);
        } else if (args.length == 2) {
            builtinPath = Path.of(args[0]);
            outputSqlPath = Path.of(args[1]);
        } else {
            throw new IllegalArgumentException(
                    "用法: BuiltinSeedSqlGenerator [<builtin.json 路径> <输出 V6 sql 路径>]"
            );
        }
        generateToFile(builtinPath, outputSqlPath);
    }

    /**
     * 读取 {@code builtinJsonPath} 并生成种子 SQL 文件到 {@code outputSqlPath}。
     * 先在内存中完整生成并校验全部字符串（含反斜杠与控制字符拦截），成功后才落盘，失败时绝不写出文件。
     */
    public static void generateToFile(Path builtinJsonPath, Path outputSqlPath) throws IOException {
        Objects.requireNonNull(builtinJsonPath, "builtinJsonPath");
        Objects.requireNonNull(outputSqlPath, "outputSqlPath");
        byte[] rawBytes = Files.readAllBytes(builtinJsonPath);
        String sql = generateSql(rawBytes);
        Path parent = outputSqlPath.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.write(outputSqlPath, sql.getBytes(StandardCharsets.UTF_8));
    }

    public static String generateSql(byte[] builtinJsonBytes) {
        Objects.requireNonNull(builtinJsonBytes, "builtinJsonBytes");
        TypePackage pkg = TypePackageReader.read(builtinJsonBytes);
        MappedRowBatch batch = TypeLibraryRowMapper.mapBuiltinPackage(pkg);
        return renderBatchToSql(
                "-- 内置类型（def/core/*）种子数据\n"
                        + "-- 由 me.mzj.baton.lang.db.BuiltinSeedSqlGenerator 从 docs/design/types/builtin.json 机械生成，请勿手工修改。\n",
                batch
        );
    }

    /**
     * 将任意 {@link MappedRowBatch} 按固定顺序渲染为无硬编码主键 {@code id} 的可移植 SQL 文本。
     */
    public static String renderBatchToSql(String headerComment, MappedRowBatch batch) {
        Objects.requireNonNull(batch, "batch");
        StringBuilder sb = new StringBuilder(16_384);
        if (headerComment != null && !headerComment.isEmpty()) {
            sb.append(headerComment);
            if (!headerComment.endsWith("\n")) {
                sb.append('\n');
            }
        }

        if (!batch.designs().isEmpty()) {
            sb.append("\n-- type_design\n");
            for (DesignRow d : batch.designs()) {
                sb.append("INSERT INTO type_design (name, description, status, finalized_at) VALUES (")
                        .append(sqlStr(d.name())).append(", ")
                        .append(sqlStr(d.description())).append(", ")
                        .append(sqlStr(d.status())).append(", ")
                        .append(d.hasFinalizedAt() ? "CURRENT_TIMESTAMP" : "NULL")
                        .append(");\n");
            }
        }

        if (!batch.typeDefs().isEmpty()) {
            sb.append("\n-- type_def\n");
            for (TypeDefRow td : batch.typeDefs()) {
                sb.append("INSERT INTO type_def (full_name, kind) VALUES (")
                        .append(sqlStr(td.fullName())).append(", ")
                        .append(sqlStr(td.kind()))
                        .append(");\n");
            }
        }

        if (!batch.typeVersions().isEmpty()) {
            sb.append("\n-- type_version\n");
            for (TypeVersionRow tv : batch.typeVersions()) {
                sb.append("INSERT INTO type_version (type_id, status, version_no, unversioned_marker, category, ")
                        .append("design_id, package_seq, name, description, sentence, language_version, ")
                        .append("change_note, upgrade_reason, deprecated, finalized_at)\nVALUES (\n    ")
                        .append(subqueryTypeDef(tv.type())).append(",\n    ")
                        .append(sqlStr(tv.status())).append(", ")
                        .append(sqlInt(tv.versionNo())).append(", ")
                        .append(sqlInt(tv.unversionedMarker())).append(", ")
                        .append(sqlStr(tv.category())).append(", ")
                        .append(tv.design() == null ? "NULL" : subqueryDesign(tv.design())).append(", ")
                        .append(sqlInt(tv.packageSeq())).append(",\n    ")
                        .append(sqlStr(tv.name())).append(", ")
                        .append(sqlStr(tv.description())).append(",\n    ")
                        .append(sqlStr(tv.sentence())).append(",\n    ")
                        .append(sqlStr(tv.languageVersion())).append(", ")
                        .append(sqlStr(tv.changeNote())).append(", ")
                        .append(sqlStr(tv.upgradeReason())).append(", ")
                        .append(tv.deprecated()).append(", ")
                        .append(tv.hasFinalizedAt() ? "CURRENT_TIMESTAMP" : "NULL")
                        .append("\n);\n");
            }
        }

        if (!batch.versionCauses().isEmpty()) {
            sb.append("\n-- type_version_cause\n");
            for (VersionCauseRow vc : batch.versionCauses()) {
                sb.append("INSERT INTO type_version_cause (version_id, seq, cause_version_id)\nVALUES (\n    ")
                        .append(subqueryTypeVersion(vc.version(), false)).append(",\n    ")
                        .append(vc.seq()).append(",\n    ")
                        .append(subqueryTypeVersion(vc.causeVersion(), false))
                        .append("\n);\n");
            }
        }

        for (VersionChildrenRows ch : batch.childrenByVersion()) {
            sb.append("\n-- children of ").append(formatVersionCommentLabel(ch.version())).append('\n');

            for (ParamRow p : ch.params()) {
                sb.append("INSERT INTO type_param (version_id, seq, identifier, name, quantity, ")
                        .append("type_ref_kind, type_version_ref_id, type_def_ref_id)\nVALUES (\n    ")
                        .append(subqueryTypeVersion(p.version(), false)).append(",\n    ")
                        .append(p.seq()).append(", ")
                        .append(sqlStr(p.identifier())).append(", ")
                        .append(sqlStr(p.name())).append(", ")
                        .append(sqlStr(p.quantity())).append(", ")
                        .append(sqlStr(p.typeRef().kind())).append(", ")
                        .append(p.typeRef().typeVersionRef() == null
                                ? "NULL"
                                : subqueryTypeVersion(p.typeRef().typeVersionRef(), false))
                        .append(", ")
                        .append(p.typeRef().typeDefRef() == null
                                ? "NULL"
                                : subqueryTypeDef(p.typeRef().typeDefRef()))
                        .append("\n);\n");
            }

            for (FieldRow f : ch.fields()) {
                DbTypeRef tr = f.typeRef();
                sb.append("INSERT INTO type_field (version_id, seq, identifier, name, quantity, min_items, max_items, ")
                        .append("value_mode, type_ref_kind, type_version_ref_id, type_def_ref_id, type_path, ")
                        .append("ref_field_id, ref_param_id, description)\nVALUES (\n    ")
                        .append(subqueryTypeVersion(f.version(), false)).append(",\n    ")
                        .append(f.seq()).append(", ")
                        .append(sqlStr(f.identifier())).append(", ")
                        .append(sqlStr(f.name())).append(", ")
                        .append(sqlStr(f.quantity())).append(", ")
                        .append(sqlInt(f.minItems())).append(", ")
                        .append(sqlInt(f.maxItems())).append(", ")
                        .append(sqlStr(f.valueMode())).append(", ")
                        .append(tr == null ? "NULL" : sqlStr(tr.kind())).append(",\n    ")
                        .append(tr == null || tr.typeVersionRef() == null
                                ? "NULL"
                                : subqueryTypeVersion(tr.typeVersionRef(), false))
                        .append(", ")
                        .append(tr == null || tr.typeDefRef() == null
                                ? "NULL"
                                : subqueryTypeDef(tr.typeDefRef()))
                        .append(", ")
                        .append(tr == null ? "NULL" : sqlStr(tr.typePath()))
                        .append(",\n    ")
                        .append(f.refField() == null ? "NULL" : subqueryField(f.refField(), true))
                        .append(", ")
                        .append(f.refParam() == null ? "NULL" : subqueryParam(f.refParam()))
                        .append(",\n    ")
                        .append(sqlStr(f.description()))
                        .append("\n);\n");
            }

            for (DeferredFieldRefUpdate upd : ch.deferredFieldRefUpdates()) {
                sb.append("UPDATE type_field SET value_mode = 'REF', type_ref_kind = NULL, ")
                        .append("type_version_ref_id = NULL, type_def_ref_id = NULL, type_path = NULL, ")
                        .append("ref_field_id = ").append(subqueryField(upd.targetField(), true)).append(", ")
                        .append("ref_param_id = NULL\nWHERE id = ")
                        .append(subqueryField(upd.field(), true))
                        .append(";\n");
            }

            for (FieldArgRow a : ch.fieldArgs()) {
                sb.append("INSERT INTO type_field_arg (field_id, seq, param_identifier, value_text)\nVALUES (\n    ")
                        .append(subqueryField(a.field(), false)).append(",\n    ")
                        .append(a.seq()).append(", ")
                        .append(sqlStr(a.paramIdentifier())).append(", ")
                        .append(sqlStr(a.valueText()))
                        .append("\n);\n");
            }

            for (FieldCheckRow fc : ch.fieldChecks()) {
                sb.append("INSERT INTO type_field_check (field_id, seq, scope, form, content)\nVALUES (\n    ")
                        .append(subqueryField(fc.field(), false)).append(",\n    ")
                        .append(fc.seq()).append(", ")
                        .append(sqlStr(fc.scope())).append(", ")
                        .append(sqlStr(fc.form())).append(", ")
                        .append(sqlStr(fc.content()))
                        .append("\n);\n");
            }

            for (TypeCheckRow tc : ch.typeChecks()) {
                sb.append("INSERT INTO type_check (version_id, seq, form, content)\nVALUES (\n    ")
                        .append(subqueryTypeVersion(tc.version(), false)).append(",\n    ")
                        .append(tc.seq()).append(", ")
                        .append(sqlStr(tc.form())).append(", ")
                        .append(sqlStr(tc.content()))
                        .append("\n);\n");
            }

            for (LiteralRefRow lr : ch.literalRefs()) {
                String checkIdSql = "NULL";
                String fieldCheckIdSql = "NULL";
                String argIdSql = "NULL";
                switch (lr.owner()) {
                    case LiteralOwner.OfTypeCheck otc -> checkIdSql = subqueryTypeCheck(otc.check());
                    case LiteralOwner.OfFieldCheck ofc -> fieldCheckIdSql = subqueryFieldCheck(ofc.fieldCheck());
                    case LiteralOwner.OfFieldArg ofa -> argIdSql = subqueryFieldArg(ofa.arg());
                }
                sb.append("INSERT INTO type_literal_ref (check_id, field_check_id, arg_id, literal_text, ")
                        .append("ref_kind, type_version_ref_id, type_def_ref_id)\nVALUES (\n    ")
                        .append(checkIdSql).append(", ")
                        .append(fieldCheckIdSql).append(", ")
                        .append(argIdSql).append(",\n    ")
                        .append(sqlStr(lr.literalText())).append(", ")
                        .append(sqlStr(lr.ref().kind())).append(", ")
                        .append(lr.ref().typeVersionRef() == null
                                ? "NULL"
                                : subqueryTypeVersion(lr.ref().typeVersionRef(), false))
                        .append(", ")
                        .append(lr.ref().typeDefRef() == null
                                ? "NULL"
                                : subqueryTypeDef(lr.ref().typeDefRef()))
                        .append("\n);\n");
            }
        }

        return sb.toString();
    }

    /**
     * 将字符串编码为单引号括起的标准 SQL 字面量：
     * 单引号转义为两个单引号；遇到反斜杠或控制字符（含换行/制表符/Unicode 控制字符）时立即抛异常拒绝。
     */
    public static String sqlStr(String value) {
        if (value == null) {
            return "NULL";
        }
        if (LexChars.hasControlChar(value)) {
            throw new IllegalArgumentException("SQL 生成器拒绝包含控制字符或换行的字符串");
        }
        StringBuilder sb = new StringBuilder(value.length() + 8);
        sb.append('\'');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\') {
                throw new IllegalArgumentException(
                        "SQL 生成器拒绝包含反斜杠的字符串（MySQL 与 H2/SQLite 转义语义不一致）: " + value
                );
            }
            if (c < 0x20 || c == 0x7F) {
                throw new IllegalArgumentException("SQL 生成器拒绝包含控制字符的字符串");
            }
            if (c == '\'') {
                sb.append("''");
            } else {
                sb.append(c);
            }
        }
        sb.append('\'');
        return sb.toString();
    }

    private static String sqlInt(Integer value) {
        return value == null ? "NULL" : Integer.toString(value);
    }

    private static String subqueryDesign(DesignKey key) {
        return "(SELECT id FROM type_design WHERE name = " + sqlStr(key.name()) + ")";
    }

    private static String subqueryTypeDef(TypeDefKey key) {
        return "(SELECT id FROM type_def WHERE full_name = " + sqlStr(key.fullName()) + ")";
    }

    private static String subqueryTypeVersion(TypeVersionKey key, boolean wrapDerived) {
        String core = "SELECT v.id FROM type_version v JOIN type_def d ON d.id = v.type_id WHERE "
                + versionWherePredicate("d", "v", key);
        return wrapDerived ? "(SELECT sub.id FROM (" + core + ") sub)" : "(" + core + ")";
    }

    private static String subqueryParam(ParamKey key) {
        return "(SELECT p.id FROM type_param p "
                + "JOIN type_version v ON v.id = p.version_id "
                + "JOIN type_def d ON d.id = v.type_id WHERE "
                + versionWherePredicate("d", "v", key.version())
                + " AND p.identifier = " + sqlStr(key.identifier()) + ")";
    }

    private static String subqueryField(FieldKey key, boolean wrapDerived) {
        String core = "SELECT f.id FROM type_field f "
                + "JOIN type_version v ON v.id = f.version_id "
                + "JOIN type_def d ON d.id = v.type_id WHERE "
                + versionWherePredicate("d", "v", key.version())
                + " AND f.identifier = " + sqlStr(key.identifier());
        return wrapDerived ? "(SELECT sub.id FROM (" + core + ") sub)" : "(" + core + ")";
    }

    private static String subqueryTypeCheck(TypeCheckKey key) {
        return "(SELECT c.id FROM type_check c "
                + "JOIN type_version v ON v.id = c.version_id "
                + "JOIN type_def d ON d.id = v.type_id WHERE "
                + versionWherePredicate("d", "v", key.version())
                + " AND c.seq = " + key.seq() + ")";
    }

    private static String subqueryFieldCheck(FieldCheckKey key) {
        return "(SELECT fc.id FROM type_field_check fc "
                + "JOIN type_field f ON f.id = fc.field_id "
                + "JOIN type_version v ON v.id = f.version_id "
                + "JOIN type_def d ON d.id = v.type_id WHERE "
                + versionWherePredicate("d", "v", key.field().version())
                + " AND f.identifier = " + sqlStr(key.field().identifier())
                + " AND fc.seq = " + key.seq() + ")";
    }

    private static String subqueryFieldArg(FieldArgKey key) {
        return "(SELECT a.id FROM type_field_arg a "
                + "JOIN type_field f ON f.id = a.field_id "
                + "JOIN type_version v ON v.id = f.version_id "
                + "JOIN type_def d ON d.id = v.type_id WHERE "
                + versionWherePredicate("d", "v", key.field().version())
                + " AND f.identifier = " + sqlStr(key.field().identifier())
                + " AND a.param_identifier = " + sqlStr(key.paramIdentifier()) + ")";
    }

    private static String versionWherePredicate(String defAlias, String verAlias, TypeVersionKey key) {
        String base = defAlias + ".full_name = " + sqlStr(key.fullName())
                + " AND " + verAlias + ".status = " + sqlStr(key.status());
        if (DbCodes.STATUS_FINAL.equals(key.status())) {
            return base + " AND " + verAlias + ".version_no = " + key.versionNo();
        }
        return base;
    }

    private static String formatVersionCommentLabel(TypeVersionKey key) {
        if (DbCodes.STATUS_FINAL.equals(key.status())) {
            return key.fullName() + "@" + key.versionNo();
        }
        return key.fullName() + " (" + key.status() + ")";
    }

    public static Path locateRepoRoot() {
        Path cur = Path.of("").toAbsolutePath().normalize();
        while (cur != null) {
            if (Files.isRegularFile(cur.resolve(DEFAULT_BUILTIN_REL))
                    && Files.isDirectory(cur.resolve("server"))) {
                return cur;
            }
            cur = cur.getParent();
        }
        throw new IllegalStateException("从当前工作目录向上未找到包含 " + DEFAULT_BUILTIN_REL + " 的仓库根目录");
    }
}
