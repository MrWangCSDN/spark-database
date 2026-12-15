# TSS 导出前全量校验 Implementation Plan

> **For agentic workers:** Use superpowers:executing-plans to implement this plan task by task.

**Goal** 工作台导出前检查全部已保存库表配置，失败时提供待修改清单。

**Architecture** 在一致快照上复用 BD 保存时的校验，失败返回结构化清单。浏览器直接根据本轮失败响应生成 CSV，修正后重试。

**Tech Stack** Java 17、Spring、JDBC、React、TypeScript、Vitest、Playwright。

**Spec** Obsidian `01 Engineering/bd/Axon配置脚本接入-系统设计.md`、同名数据模型和 API 接口的「导出 TSS 配置前全量校验」章节。

## Global Constraints

只处理类型 2。沿用 GET /api/configurations/export-tss 与 V1 输出。无 DDL、无缓存或配置写入、不执行业务取数。沿用 compare.field-match-by-name 默认 true，位置模式按两侧实际列序验证。对每条失败配置返回一个首要原因。

## Review Focus

- 先遇失败仍检查后续配置，同表不同固定代码分别定位，禁止部分脚本。
- 数据库已删列或撤销唯一索引、存量字段和键不一致时阻拦，别名键、两端列序变化和名称模式空位置合法。
- 连接失败不能泄露连接信息。库表检查放在元库事务外，连接按本次导出复用并释放，避免修改期间导出旧文件。
- 清单可分派到已有修订人，编辑保留清单，CSV 提供全部失败项并防止单元格公式。
- 修改后重新校验，仍失败时显示最新错误，成功只下载 SQL，清除旧报告。

### Task 1: 服务端验证与失败响应

**Files** `compare-service/src/main/java/cn/sunline/tss/compare/configuration/` 下 TssConfigurationExporter、TssConfigurationExportController、ConfigurationSqlAnalyzer、ConfigurationSqlInspector、ConfigurationService、ConfigurationRepository 和共享校验代码，`compare-service/src/test/java/cn/sunline/tss/compare/configuration/TssConfigurationExportTest.java`、同目录 ConfigurationSqlApiTest、PostgresConfigurationSqlTest，README.md。

**Interfaces** 使用 ConfigurationCommand、ConfigurationSqlAnalysis 和已保存的字段规则。GET /api/configurations/export-tss 成功仍为 application/sql。422 返回 code、message、traceId、total、issues，行含 bcompIndex、comparisonCode、sourceTableName、configurationName、module、reviserName、reviserUsername、code、message。

- [x] 修改导出测试为实际两侧业务库，加入类型、字段、主表、唯一键、EXPLAIN、缺连接、脚本保真、并发变更及多失败配置测试。先用 `mvn -o -B -ntp -Plocal-servlet-tests -Dgauss-jdbc.version=6.0.0 -Dskip.installnodenpm=true -Dskip.npm=true -pl compare-service -Dtest=TssConfigurationExportTest,ConfigurationSqlApiTest,PostgresConfigurationSqlTest test` 观察旧代码错误放行。
- [x] 复用保存规则与候选业务键确认。用只读一致快照导出，验证实际字段与键，批内复用连接，对每个失败项收集安全诊断。保留原成功协议，补充 README。
- [x] 再运行同一命令，要求全部通过。提交服务端、测试与计划。

### Task 2: 工作台失败清单和重试

**Files** `compare-ui/src/api/client.ts`、`compare-ui/src/api/types.ts`、`compare-ui/src/pages/DashboardPage.tsx`、同目录 DashboardPage.test.tsx、清单组件、样式和 `compare-ui/e2e/`。

**Interfaces** 读取任务 1 的 422 响应。下载失败配置清单不再发请求，编辑进入 /configurations/{index} 的新标签页。使用原导出接口复查。

- [x] 为工作台编写多项失败、修订人、分页下载全部 CSV、安全编码、编辑和成功重试测试。运行 `cd compare-ui && npm test -- --run src/pages/DashboardPage.test.tsx` 观察旧页面没有清单。
- [x] 保留普通错误。结构化失败时显示清单并支持编辑、下载和重查。导出期间禁用重复提交。
- [x] 运行 `cd compare-ui && npm test -- --run && npm run build` 及 Chromium 场景，要求通过。提交 UI 及其测试。

## Final verification

全量 compare-service 测试和打包，检查打包静态文件，检查浏览器导出行为以及 git diff --check。执行独立代码审查，按发现补测试及修复。

## Review and verification

- [x] 在 PostgreSQL 重现错误回显查询字面量，改为只在导出清单使用可分派的说明。
- [x] 覆盖旧标识与真实数字后缀表、损坏的物理回查映射、空白或重复的字段规则和长整数编号。
- [x] 拦截 Axon 回补端拒收的重复身份与 NUL 字符。通过前端、浏览器、服务及 Spark 回归，并确认本次免迁移。
