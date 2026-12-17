package me.mzj.baton.lang.link;

import me.mzj.baton.lang.cases.H2SandboxDatabase;
import me.mzj.baton.lang.db.DraftTableOps;
import me.mzj.baton.lang.db.DbCodes;
import me.mzj.baton.lang.db.JdbcTransactions;
import me.mzj.baton.lang.db.JdbcTypeCatalog;
import me.mzj.baton.lang.db.VersionTableOps;
import me.mzj.baton.lang.lex.BuiltinTypeRef;
import me.mzj.baton.lang.lex.DefPosition;
import me.mzj.baton.lang.lex.StaticTypeRef;
import me.mzj.baton.lang.lex.TypeRef;
import me.mzj.baton.lang.model.BuiltinTypes;
import me.mzj.baton.lang.model.CatalogEntry;
import me.mzj.baton.lang.model.CompositeTypeDef;
import me.mzj.baton.lang.model.DesignInfo;
import me.mzj.baton.lang.model.FinalizedEntryReader;
import me.mzj.baton.lang.model.FinalizedEntryReader.FinalizedEntrySpec;
import me.mzj.baton.lang.model.InMemoryTypeCatalog;
import me.mzj.baton.lang.model.LanguageVersion;
import me.mzj.baton.lang.model.LibraryInputReader;
import me.mzj.baton.lang.model.PackageKind;
import me.mzj.baton.lang.model.TypeCatalog;
import me.mzj.baton.lang.model.TypePackage;
import me.mzj.baton.lang.model.ValueTypeEntry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 步骤 3.2 纯内核依赖树解析器（{@link DependencyTreeResolver}、{@link LinkCheckResult}、{@link LinkProblem}）
 * 与 {@link LinkRuntimeService#checkLinkOnConnection} 双目录实现单元测试。
 */
class DependencyTreeResolverTest {

    private static final String ZEBRA_V1_JSON = """
            {
              "identifier": "def/b/zebra",
              "version": 1,
              "deprecated": true,
              "name": "斑马底层",
              "params": [
                { "identifier": "tag", "name": "标签", "quantity": "必填", "type": "def/core/text" }
              ],
              "sentence": "{code}，{ref_code}",
              "fields": [
                {
                  "identifier": "code",
                  "name": "代号",
                  "quantity": "列表",
                  "list_spec": { "min_items": 1 },
                  "type": "def/core/text",
                  "description": "代号列表，文本含 def/b/fake_in_desc@1",
                  "field_checks": [
                    {
                      "scope": "每项",
                      "form": "表达式",
                      "content": "{code} 不等于 \\"def/b/quoted_ignored@9\\" 且 {$tag} 不等于 \\"\\""
                    },
                    {
                      "scope": "整体",
                      "form": "自然语言",
                      "content": "自然语言文字提到 def/b/nl_ignored@9 不进入静态依赖树"
                    }
                  ]
                },
                {
                  "identifier": "ref_code",
                  "name": "选代号",
                  "quantity": "必填",
                  "ref_target": "code",
                  "description": "引用字段"
                }
              ]
            }
            """;

    private static final String ALPHA_V1_JSON = """
            {
              "identifier": "def/b/alpha",
              "version": 1,
              "name": "阿尔法叶",
              "sentence": "{val_def}：{dyn_val}",
              "fields": [
                {
                  "identifier": "val_def",
                  "name": "值定义",
                  "quantity": "必填",
                  "type": "def/core/value_type_def",
                  "description": "动态值类型定义"
                },
                {
                  "identifier": "dyn_val",
                  "name": "动态值",
                  "quantity": "必填",
                  "type": "{val_def}",
                  "description": "动态类型路径不进入静态依赖树"
                }
              ]
            }
            """;

    private static final String MIDDLE_V2_JSON = """
            {
              "identifier": "def/b/middle",
              "version": 2,
              "name": "中层入口",
              "sentence": "{z}；{title}",
              "fields": [
                {
                  "identifier": "z",
                  "name": "斑马项",
                  "quantity": "必填",
                  "type": "def/b/zebra@1",
                  "arguments": [
                    { "param": "tag", "value": "\\"def/b/arg_ignored@9\\"" }
                  ]
                },
                {
                  "identifier": "title",
                  "name": "标题",
                  "quantity": "必填",
                  "type": "def/core/text",
                  "description": "标题"
                }
              ],
              "type_checks": [
                {
                  "scope": "本身",
                  "form": "表达式",
                  "content": "{title} 不属于 def/b/alpha@1"
                }
              ]
            }
            """;

    @Test
    void resolveAndCheckReturnsSortedCompleteFinalizedEntriesOnBothInMemoryAndJdbcCatalogs() throws Exception {
        FinalizedEntrySpec zebraSpec = FinalizedEntryReader.readEntry(ZEBRA_V1_JSON, false);
        FinalizedEntrySpec alphaSpec = FinalizedEntryReader.readEntry(ALPHA_V1_JSON, false);
        FinalizedEntrySpec middleSpec = FinalizedEntryReader.readEntry(MIDDLE_V2_JSON, false);
        StaticTypeRef entryRef = new StaticTypeRef("def/b/middle", 2);

        // 1. 纯内存 InMemoryTypeCatalog（故意按 zebra -> middle -> alpha 非字典序装入）
        InMemoryTypeCatalog memCatalog = InMemoryTypeCatalog.withBuiltins();
        memCatalog.addFinalized(zebraSpec.entry());
        memCatalog.addFinalized(middleSpec.entry());
        memCatalog.addFinalized(alphaSpec.entry());

        LinkCheckResult memResult = DependencyTreeResolver.resolveAndCheck(memCatalog, entryRef);
        assertPassedResultWithFullDefinitions(memResult, entryRef, alphaSpec, middleSpec, zebraSpec);

        // 2. 数据库版 JdbcTypeCatalog.onConnection(conn).withoutDrafts()（经 LinkRuntimeService.checkLinkOnConnection）
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            String langVer = LanguageVersion.CURRENT.format();
            new JdbcTypeCatalog(sandbox.dataSource())
                    .storeFinalizedEntries(List.of(zebraSpec, alphaSpec, middleSpec), langVer);

            LinkCheckResult jdbcResult = JdbcTransactions.read(
                    sandbox.dataSource(),
                    conn -> LinkRuntimeService.checkLinkOnConnection(conn, entryRef)
            );
            assertPassedResultWithFullDefinitions(jdbcResult, entryRef, alphaSpec, middleSpec, zebraSpec);
        }
    }

    @Test
    void resolverStrictlyIsolatesDraftsAndNeverReadsOrExpandsOpenDraftDefinitions() throws Exception {
        String draftJson = """
                {
                  "identifier": "def/iso/draft_target",
                  "name": "进行中草稿",
                  "sentence": "{deep}",
                  "fields": [
                    {
                      "identifier": "deep",
                      "name": "深层未定稿",
                      "quantity": "必填",
                      "type": "def/iso/deeper_unfinalized",
                      "description": "绝不应被链接解析器访问"
                    }
                  ]
                }
                """;
        String corruptHolderJson = """
                {
                  "identifier": "def/iso/corrupt_holder",
                  "version": 1,
                  "name": "损坏持有者",
                  "sentence": "{child}",
                  "fields": [
                    {
                      "identifier": "child",
                      "name": "草稿子项",
                      "quantity": "必填",
                      "type": "def/iso/draft_target",
                      "description": "引用未定稿静态类型"
                    }
                  ]
                }
                """;
        CompositeTypeDef draftDef = LibraryInputReader.readDraftEntry(draftJson);
        FinalizedEntrySpec corruptSpec = FinalizedEntryReader.readEntry(corruptHolderJson, false);

        // 1. 包装 TypeCatalog：只要 findDraft 被调用即立刻断言失败
        InMemoryTypeCatalog backing = InMemoryTypeCatalog.withBuiltins();
        backing.loadPackage(new TypePackage(
                LanguageVersion.CURRENT,
                PackageKind.DESIGN,
                new DesignInfo("进行中设计", null),
                List.of(),
                List.of(draftDef)
        ));
        backing.addFinalized(corruptSpec.entry());
        TypeCatalog draftForbiddingCatalog = new DraftForbiddingTypeCatalog(backing);

        LinkCheckResult res1 = DependencyTreeResolver.resolveAndCheck(
                draftForbiddingCatalog,
                new StaticTypeRef("def/iso/corrupt_holder", 1)
        );
        assertThat(res1.linked()).isFalse();
        assertThat(res1.resolvedEntries()).isEmpty();
        assertThat(res1.problems()).containsExactly(
                new LinkProblem.L1Unavailable(
                        DefPosition.parse("def/iso/corrupt_holder@1#child"),
                        "def/iso/draft_target"
                )
        );

        // 入口本身仅有草稿尚未定稿时，同样绝不调用 findDraft，只报入口一条 L1
        LinkCheckResult resEntryOnlyDraft = DependencyTreeResolver.resolveAndCheck(
                draftForbiddingCatalog,
                new StaticTypeRef("def/iso/draft_target", 1)
        );
        assertThat(resEntryOnlyDraft.linked()).isFalse();
        assertThat(resEntryOnlyDraft.problems()).containsExactly(
                new LinkProblem.L1Unavailable(
                        DefPosition.parse("def/iso/draft_target@1"),
                        "def/iso/draft_target@1"
                )
        );

        // 2. 真实 H2 库同时存在进行中设计草稿与损坏 FINAL 版本时，LinkRuntimeService.checkLinkOnConnection 严格隔离草稿
        try (H2SandboxDatabase sandbox = H2SandboxDatabase.open(true)) {
            String langVer = LanguageVersion.CURRENT.format();
            Set<String> builtinNames = collectBuiltinNames();
            JdbcTransactions.write(sandbox.dataSource(), conn -> {
                DraftTableOps.insertDesign(conn, "进行中设计", null, DbCodes.DESIGN_OPEN);
                DraftTableOps.insertDraft(conn, "进行中设计", 1, draftDef, langVer, List.of());
                VersionTableOps.insertCorruptedFinalizedVersionForSeed(
                        conn,
                        corruptSpec,
                        langVer,
                        builtinNames,
                        Set.of()
                );
                return null;
            });

            LinkCheckResult jdbcRes = JdbcTransactions.read(
                    sandbox.dataSource(),
                    conn -> LinkRuntimeService.checkLinkOnConnection(
                            conn,
                            new StaticTypeRef("def/iso/corrupt_holder", 1)
                    )
            );
            assertThat(jdbcRes.linked()).isFalse();
            assertThat(jdbcRes.problems()).containsExactly(
                    new LinkProblem.L1Unavailable(
                            DefPosition.parse("def/iso/corrupt_holder@1#child"),
                            "def/iso/draft_target"
                    )
            );
        }
    }

    @Test
    void linkProblemComparatorOrdersByRuleAtAndTargetAndValidatesDefensiveInvariants() {
        LinkProblem l2b = new LinkProblem.L2Conflict(
                DefPosition.parse("def/a/root@1"),
                "def/a/zeta",
                List.of(1, 3)
        );
        LinkProblem l2a = new LinkProblem.L2Conflict(
                DefPosition.parse("def/a/root@1"),
                "def/a/alpha",
                List.of(1, 2)
        );
        LinkProblem l1b = new LinkProblem.L1Unavailable(
                DefPosition.parse("def/a/root@1#f2"),
                "def/a/missing_a@1"
        );
        LinkProblem l1a2 = new LinkProblem.L1Unavailable(
                DefPosition.parse("def/a/root@1#f1"),
                "def/a/missing_z@1"
        );
        LinkProblem l1a1 = new LinkProblem.L1Unavailable(
                DefPosition.parse("def/a/root@1#f1"),
                "def/a/missing_a@1"
        );

        List<LinkProblem> sorted = new ArrayList<>(List.of(l2b, l1b, l2a, l1a2, l1a1));
        sorted.sort(LinkProblem.COMPARATOR);
        assertThat(sorted).containsExactly(l1a1, l1a2, l1b, l2a, l2b);

        // 防御拷贝验证：外部修改原列表不影响 L2Conflict，且 versions() 不可变
        List<Integer> mutableVers = new ArrayList<>(List.of(1, 2, 4));
        LinkProblem.L2Conflict copied = new LinkProblem.L2Conflict(
                DefPosition.parse("def/a/root@1"),
                "def/a/shared",
                mutableVers
        );
        mutableVers.add(9);
        assertThat(copied.versions()).containsExactly(1, 2, 4);
        assertThatThrownBy(() -> copied.versions().add(5))
                .isInstanceOf(UnsupportedOperationException.class);

        // L2Conflict 非法参数反例：少于 2 个版本、含 <= 0 版本、非严格升序/含重复、at 带成员
        DefPosition rootAt = DefPosition.parse("def/a/root@1");
        assertThatThrownBy(() -> new LinkProblem.L2Conflict(rootAt, "def/a/x", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LinkProblem.L2Conflict(rootAt, "def/a/x", List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LinkProblem.L2Conflict(rootAt, "def/a/x", List.of(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LinkProblem.L2Conflict(rootAt, "def/a/x", List.of(0, 1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LinkProblem.L2Conflict(rootAt, "def/a/x", List.of(-2, 1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LinkProblem.L2Conflict(rootAt, "def/a/x", List.of(2, 1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LinkProblem.L2Conflict(rootAt, "def/a/x", List.of(1, 1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LinkProblem.L2Conflict(
                DefPosition.parse("def/a/root@1#f1"), "def/a/x", List.of(1, 2)))
                .isInstanceOf(IllegalArgumentException.class);

        // LinkCheckResult 不变量反例
        StaticTypeRef unversioned = (StaticTypeRef) TypeRef.parse("def/a/root");
        assertThatThrownBy(() -> LinkCheckResult.failed(unversioned, List.of(l1a1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LinkCheckResult.passed(new StaticTypeRef("def/a/root", 1), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LinkCheckResult.failed(new StaticTypeRef("def/a/root", 1), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static void assertPassedResultWithFullDefinitions(
            LinkCheckResult result,
            StaticTypeRef entryRef,
            FinalizedEntrySpec alphaSpec,
            FinalizedEntrySpec middleSpec,
            FinalizedEntrySpec zebraSpec
    ) {
        assertThat(result.linked()).isTrue();
        assertThat(result.entryType()).isEqualTo(entryRef);
        assertThat(result.problems()).isEmpty();
        assertThat(result.resolvedEntries())
                .extracting(CatalogEntry.FinalizedEntry::fullName)
                .containsExactly("def/b/alpha", "def/b/middle", "def/b/zebra");
        assertThat(result.resolvedEntries().get(0)).isEqualTo(alphaSpec.entry());
        assertThat(result.resolvedEntries().get(1)).isEqualTo(middleSpec.entry());
        assertThat(result.resolvedEntries().get(2)).isEqualTo(zebraSpec.entry());
        assertThat(result.resolvedEntries().get(2).deprecated()).isTrue();
    }

    private static Set<String> collectBuiltinNames() {
        TypePackage pkg = BuiltinTypes.packageDef();
        Set<String> out = new HashSet<>();
        for (ValueTypeEntry vt : pkg.valueTypes()) {
            out.add(vt.identifier().name());
        }
        for (CompositeTypeDef ct : pkg.types()) {
            out.add(ct.identifier().format());
        }
        return Set.copyOf(out);
    }

    private static final class DraftForbiddingTypeCatalog implements TypeCatalog {

        private final TypeCatalog delegate;

        private DraftForbiddingTypeCatalog(TypeCatalog delegate) {
            this.delegate = delegate;
        }

        @Override
        public Optional<CatalogEntry> findByName(String typeName, String designName) {
            throw new AssertionError("DependencyTreeResolver 不应调用 findByName");
        }

        @Override
        public Optional<CatalogEntry.BuiltinEntry> findBuiltin(BuiltinTypeRef ref) {
            return delegate.findBuiltin(ref);
        }

        @Override
        public Optional<CatalogEntry.DraftEntry> findDraft(String fullName, String designName) {
            throw new AssertionError("DependencyTreeResolver 严禁调用 findDraft: " + fullName);
        }

        @Override
        public Optional<CatalogEntry.FinalizedEntry> findFinalized(String fullName, int version) {
            return delegate.findFinalized(fullName, version);
        }

        @Override
        public Optional<CatalogEntry.FinalizedEntry> findLatestFinalized(String fullName) {
            throw new AssertionError("DependencyTreeResolver 不应调用 findLatestFinalized");
        }

        @Override
        public List<CatalogEntry.FinalizedEntry> listFinalizedEntries() {
            throw new AssertionError("DependencyTreeResolver 不应调用 listFinalizedEntries");
        }
    }
}
