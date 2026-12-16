# EXISTS 内单列 IN 分组计数 Implementation Plan

> **For agentic workers** Use superpowers:executing-plans to implement this plan task by task.

**Goal** 保持三段 NOT EXISTS 及其中按交易笔数筛选的单列 IN 原文，在 BD、TSS 导出、Axon 登记和回补中一致处理。

**Architecture** 沿用 JSQLParser 与 Druid，识别允许的子查询位置和计数节点。保存和导出复用 BD 的同一解析入口，Axon 使用现有登记与回补链路。

**Tech Stack** Java 17、JSQLParser 4.9、Druid 1.2.24、PostgreSQL、H2、Vue、Vitest、Spark JDBC。

**Spec** Obsidian `01 Engineering/bd/数据库比对管理台-系统设计.md` 与 `01 Engineering/axon-link-server/回放数据库比对字段登记-系统设计.md` 的 2026-12-16 分组 IN 章节及配套接口与数据模型。

## Global Constraints

单条只读 SELECT，不改业务谓词。只在 EXISTS 或 NOT EXISTS 的 WHERE 中支持单列 IN 子查询、多表关联、按所选列 GROUP BY、HAVING 比较 COUNT(*) 或 COUNT(1) 与整数。保留原来的来源表、完整键、两侧 EXPLAIN、函数白名单和存储格式。无 DDL 或新增依赖。

## Review Focus

- 多段并列条件、逗号多表、显式 JOIN、result_q 及 orig / dest 包装均能解析。
- 零笔、一笔、两笔时仅一笔命中，不能把统计行数改成统计有值字段。
- 多列、错分组、普通 IN 子查询、NOT IN、嵌套加深、非法函数和锁均应拒绝。
- 两侧任一错误仍阻止 TSS 文件下载，普通常量 IN 和原有日期查询不受影响。
- 回补仅沿用最外层主表、列和键，不能把内层 COUNT 或筛选表算入。

### Task 1: BD 查询、保存和 TSS 导出

**Files** `compare-service/src/main/java/cn/sunline/tss/compare/` 下 database/ReadOnlySql.java、configuration/ConfigurationQuery.java、configuration/GroupedIn.java。测试在对应测试目录 GroupedInTest、ConfigurationSqlApiTest、PostgresConfigurationSqlTest 和 TssConfigurationExportTest。使用说明在 README.md。

**Interfaces** 继续用 ConfigurationQuery.parse(String, boolean)，两侧沿用 ConfigurationSqlAnalyzer.inspect 与 TssExportValidation.check，输出 TSS V1。

- [x] 写入原 SQL 和包装解析、计数正反例、表和列、配置保存及下载测试，核对 PostgreSQL 的结果集合。
- [x] 以下命令应先因旧解析拒绝合法 COUNT(*) 且允许越界筛选失败。
- [x] 限定配置解析的复杂回退条件，校验 IN 的位置、单列分组和笔数比较，复用原有只读及双侧检查。
- [x] 在临时 PostgreSQL 设置 BD_SQL_TEST_PG_URL、用户和密码，运行 `mvn -o -B -ntp -Plocal-servlet-tests -Dgauss-jdbc.version=6.0.0 -Dskip.installnodenpm=true -Dskip.npm=true -pl compare-service -Dtest=GroupedInTest,ConfigurationSqlApiTest,TssConfigurationExportTest,PostgresConfigurationSqlTest test`，全部通过，提交 BD 改动。

### Task 2: Axon 登记、版本及回补

**Files** Axon-Link 后端 `src/main/java/com/axonlink/ai/replay/dbcompare/service/ReplayDatabaseComparisonCustomSqlAnalyzer.java` 及对应测试目录 ReplayDatabaseComparisonCustomSqlAnalyzerTest、ReplayDatabaseComparisonConfigScriptGeneratorTest、ReplayDatabaseComparisonServiceTest。

**Interfaces** 同一 SQL 经 parseSql(String) 和 prepare 校验。保留所有辅助基础表可见性检查，新增内层表不作为登记表或键。

- [ ] 增加并列筛选、错误计数、查询位置、不可见表、脚本和回补测试，先确认原分析器拒绝有效语句。
- [ ] 按节点授权单列分组 IN 和 HAVING 中的唯一计数，保留其他聚合和嵌套限制。
- [ ] 在后端执行 `mvn -o -B -ntp -Dtest=ReplayDatabaseComparisonCustomSqlAnalyzerTest,ReplayDatabaseComparisonConfigScriptGeneratorTest,ReplayDatabaseComparisonServiceTest,BdTssBackfillScriptTest test`，全部通过，提交后端改动。

### Task 3: 登记帮助及演示

**Files** Axon-Link 前端 `src/components/replay/ReplayDatabaseComparisonCustomSqlEditor.vue` 及同名 spec.js、`public/feature-demos/database-comparison.html`、`src/components/feature-demos/DatabaseComparisonDemoPage.spec.js`。

**Interfaces** 与任务 1、2 同一范围，提交的 SQL 原文不变，不增加开关。

- [ ] 测试帮助、示例和提交内容，确认原界面仍然写着不支持 IN。
- [ ] 更新提示和演示，说明仅命中一笔的含义。执行 `npm test -- ReplayDatabaseComparisonCustomSqlEditor DatabaseComparisonDemoPage`，全部通过，提交前端改动。

## 最终验收

在本机用同一 SQL 验证 Axon 登记、生成配置、BD 校验、TSS 导出、Axon 回补及 Spark 读取，核对原文和结果。两端前后端套件和打包验证通过，记录现场环境限制。
