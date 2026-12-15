# BD 逐条识别失效差异规则 Implementation Plan

> **For agentic workers:** Use superpowers:executing-plans to implement this plan task by task. Track each step below.

**Goal** 重新比对后跳过失效的规则，其他规则仍然过滤。操作者能逐条查看原因。

**Architecture** 使用本次全量存档的结果字段检查规则，冻结失效原因。仅对有效规则执行原有的分页计算，页面及 Excel 复用同一版本。

**Tech Stack** Java 17、Spring JDBC、JSQLParser、POI、React、TypeScript、Vitest、Playwright。

**Spec** Obsidian `01 Engineering/bd/全量差异存档与规则过滤-系统设计.md`、同名数据模型和 API 接口的「按比对结果逐条识别失效规则」章节。

## Global Constraints

不得改全局启用状态。保留完整的保存检查、七自然日保留、原始视图、手动版本与失败回滚。无新增 DDL、Spark 变更或运行依赖。

## Review Focus

- 10 条中 2 条失效，另外 8 条照常运行，不能只执行一条规则中仍存在的目标列。
- 全部失效须保留所有原始差异，不能误记为零命中。实际运行错误必须回滚。
- 同一规则绑定多个配置，最新运行只影响对应配置，历史、过期和无归档不能冒充当前。
- 修改或删除规则后已选版本的页面与 Excel 仍一致。旧版快照无新增属性。
- 表格中逐条原因可悬停、键盘和点击查看，长文本不截断，切换到原始视图不残留。

---

### Task 1: 规则预检、冻结与管理列表

**Files** `compare-service/src/main/java/cn/sunline/tss/compare/filter/` 下 FilterExpression、FilterRule、ArchiveFilterPass、SavedFilters、DifferenceRules、FilterController、ArchiveRuleCheck。测试在 `compare-service/src/test/java/cn/sunline/tss/compare/filter/RuleApiTest.java` 和同目录 FilterExpressionTest。

**Interfaces** 复用 FilterExpression.compile 和完整目标校验。FilterRule.invalidReason 可选字符串，FilterSummary.ruleHits 仅列实际执行过的规则。GET /api/difference-rules?checkLatest=true 的 latestIssues 按配置含 configurationId、runId、publishedAt、reason。

- [x] 写入删列、改名、类型、条件与目标同时缺列、有效零命中、全部失效及版本检索测试。运行下方命令确认旧实现报错或不返回诊断。
- [x] 从条件语法树取字段，在扫描前校验全部目标，保存失效原因，保留执行错误回滚。重跑并确认当前、手动及批量通过。
- [x] 补管理页多绑定、过期、同秒及停用测试，确认旧响应缺诊断。按页批量读取最近可用归档头并检查，不扫描明细。
- [x] 运行 `mvn -o -B -ntp -Plocal-servlet-tests -Dgauss-jdbc.version=6.0.0 -Dskip.installnodenpm=true -Dskip.npm=true -pl compare-service -Dtest=RuleApiTest,FilterExpressionTest,ArchiveFilterParallelTest,SavedFilterSnapshotTest test`，要求全部通过。提交预检、快照、列表及测试。

### Task 2: 导出失效原因

**Files** `compare-service/src/main/java/cn/sunline/tss/compare/result/` 下 FullArchiveRepository、FullArchiveWorkbookWriter、DailyResultExportData、DailyResultExportProjection、DailyResultWorkbookWriter、RuleReasonCells。测试在 `compare-service/src/test/java/cn/sunline/tss/compare/result/FullArchiveFlowTest.java`、同目录 DuplicateKeysApiTest 和 DailyResultWorkbookWriterTest。

**Interfaces** 使用 Task 1 的 rules[].invalidReason。过滤统计“规则命中”在前五列后追加状态和原因。每日工作簿存在失效项才加“失效规则”。

- [x] 用 POI 读取两种导出，断言规则失效与未命中分别显示，原始版本无警告、历史版本保留原因。运行下方命令确认旧导出缺列。
- [x] 将冻结信息传给写表逻辑，核对含重复键的导出、版本和已过滤数量。
- [x] 运行 `mvn -o -B -ntp -Plocal-servlet-tests -Dgauss-jdbc.version=6.0.0 -Dskip.installnodenpm=true -Dskip.npm=true -pl compare-service -Dtest=FullArchiveFlowTest,DailyResult*Test,FullArchive*Test,DuplicateKeysApiTest test`，要求通过，提交导出与测试。

### Task 3: 逐条查看并修复

**Files** `compare-ui/src/api/types.ts`、`compare-ui/src/components/RuleWarnings.tsx` 和同名 CSS、`compare-ui/src/pages/` 下 DifferenceRulesPage、DailyResultsPage、DailyResultDetailPage、FullArchivesPage、FullArchiveDetailPage、DailyResultsPage.test.tsx，`compare-ui/e2e/full-archive-rules.spec.ts` 与 README.md。

**Interfaces** 读取 Task 1 的 latestIssues、rules、ruleHits、批量 message，沿用过滤版本与已有规则编辑路由。

- [x] 对失效数、具体原因、同一条规则跨配置、未命中、原始切换、点击与悬停补页面和浏览器用例，确认原功能缺少提示。
- [x] 增加共用原因展示组件，接入管理、每日和全量页面。说明只跳过失效项、全部失效保留原始差异及修改流程。
- [x] 在 compare-ui 以 Node 22 执行 `npm test -- --run && npm run build && npm run e2e`，全部通过后提交。

## 最终验收

运行 compare-service 全套测试、核对构建包静态资源和 Git 范围，按审核意见验证修复，交付可在内网重建的源码包。BD 不主动推送。
