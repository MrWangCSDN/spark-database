# Automatic Batch Connections Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 不超过两条连接时免选择并沿用各配置原有方向，超过两条才要求选择。

**Architecture:** 页面完整刷新列表后决定模式，自动请求显式 useConfigurationDatabases=true；服务逐项解析默认引用、校验端点并写既有任务快照。自动允许各配置方向不同，预检逐项显示实际连接；Worker/Spark协议和数据库结构不变。

**Tech Stack:** Java17 / Spring JDBC / React+TypeScript / H2 / Vitest / Playwright.

**Spec:** `/Users/wangshanhe/.codex/worktrees/bd-import-retention-20261126/obsidian/01 Engineering/bd/批次发起选择数据库连接-系统设计.md` 与数据模型/API。用户已明确确认“沿用各核对配置原有的两侧连接”。延续当前已授权实施、main同步及源码交付，不重复请求批准。

## Global Constraints

- 1～2条连接自动沿用每条配置的ORIG_DATABASE_ID/DEST_DATABASE_ID，允许反向/同库；0条阻止发起；超过2条才显示并要求两侧选择。
- useConfigurationDatabases只接受JSON true/false/null，拒绝数字/字符串/数组/对象，不全局改变Jackson行为。请求 useConfigurationDatabases=true 与任一非null连接ID互斥；缺省/false保留两侧ID必填。显式旧客户端仍兼容，不因列表只有两条而拒绝显式对。
- 自动模式在preview及create重新验证真实连接数量。>2返回BATCH_CONNECTIONS_REQUIRED；创建阶段转BATCH_PREVIEW_STALE，不得执行陈旧自动预检。
- SQL默认ID缺失/非法/已删除/端点不可用列为逐项blocked，允许排除。缺失配置维持原CONFIGURATION_NOT_FOUND优先。请求/错误不得回显凭据。
- Task四列/21参数/结果最后成功一份/七天清理均不变。无新增DDL或环境变量。
- BatchPreview.databaseContext可null，只有所有项完整且统一才返回；每个BatchPreviewItem追加可选databaseContext。批次摘要null使用中性文案，不伪称混合方向为历史缺失。
- 配置hash只包含实际使用的连接，读取的新默认ID必须从原配置投影hash中剔除（包括自动模式，实际ID已在端点hash）。保持既有显式批次的可比较hash。
- FAILED自动模式使用当前配置默认方向、保留日期/时点；>2延续新鲜来源统一快照预填和手选。页面不得在缓存列表刷新未完成时自动决定模式。
- 复用现有隔离worktree，BASE=8f117d1。Java测试仅local-servlet-tests/JDBC6.0.0，本机不交付测试JAR；生产profile保留。

## Review Focus

- A→B、B→A、A→A在同一自动批次，快照与预检各自正确（Task1/2）。
- 预检后新增第三条或改默认引用/端点，提交必须过期且零任务（Task1）。
- 一坏默认引用不阻断整批预检，排除后可创建（Task1）。
- 缓存2条但新鲜列表3条：加载期间不自动预检，最终必须手选（Task2）。
- 来源历史未知与当前仅两条：自动沿用当前默认，不提交来源旧ID（Task1/2）。

### Task 1: Backend automatic mode and snapshots

**Files:** compare-service batch BatchRequest/PreviewItem/Service/Repository and BatchApiTest (or new test in same package); retain existing constructors.
**Interfaces:** BatchRequest appends Boolean useConfigurationDatabases after destinationDatabaseId, preserve 11/9-arg overloads. BatchPreviewItem appends optional @JsonInclude(NON_NULL) TaskDatabaseContext databaseContext after configurationChangeUnknown, preserve 10/9-arg overloads. No changes to shared Task DTO/schema/Spark.
- [x] RED HTTP tests: auto ALL/SELECTED/FAILED with2; mixed forward/reverse/same pair;1+0;>2;flag+IDs rejected;missing flag still required;bad default IDs/credentials per-item;exclusion;count/default/endpoint change stale;idempotence;existing explicit retry hash compatibility.
- [x] Implement capped inventory read (at most3 sufficient), read configuration default IDs, per-item endpoint validation/context/hash, uniform preview context and task snapshots. No per-config SQL roundtrips for endpoints. Preserve explicit request behavior.
- [x] GREEN scoped BatchApi and full service; inspect skipped external DB only. Record log paths, counts, concerns; root owns commit.

### Task 2: UI mode switching and per-item directions

**Files:** compare-ui only: types.ts/BatchCreatePage/BatchDetailPage/tests/test server/e2e as needed.
**Interfaces:** BatchRequest optional originDatabaseId/destinationDatabaseId/useConfigurationDatabases?:boolean. BatchPreview.databaseContext nullable. BatchPreviewItem.databaseContext?:TaskDatabaseContext|null. Backend Task1 owns Java DTO names verbatim.
- [x] RED tests for fresh2 automatic hidden controls and body flag (ALL/SELECTED),1same/0empty,3requires choices,FAILED ignores source inauto,mixed item directions,cached2→fresh3 and preview invalidation. Existing manual tests need fixtures>2; keep unsafe IDs/null-name/paging regressions meaningful.
- [x] Implement fresh complete inventory decision, auto note, manual selectors only>2; automatic body contains flag and no IDs. Loading/error block previews. Preserve all prior manual selection/refetch safeguards. Null summary uses neutral copy; preview row shows actual direction.
- [x] GREEN full UI tests/build/Chromium E2E. Capture API bodies and automatic path in real-browser e2e; keep manual e2e with3+fixture. Report log paths/counts; root owns commit.

### Task 3: Review, docs and delivery

**Files:** migration guide/README, this plan, canonical design three docs/overview/index/log; source archive under target.
- [x] Inspect combined changes, one fresh final review; fix material findings with regression evidence. Service/UI full suites each once after final changes; unchanged Spark suite need not repeat without concern.
- [x] Update guide: conditional selection, same four-column migration only when not already applied; no new config. Record evidence in canonical vault and non-force push.
- [x] Commit, verify source ZIP against HEAD/UI/CRC/SHA with no runtime credentials, and integrate through a normal main push after ancestor check. Final delivery regenerates the audited archive at this final bookkeeping commit and confirms remote SHA before returning the link.
