# Batch Database Selection Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 全部/所选批次明确选择原侧和目标侧，任务实际执行、重发与结果标签保持一致。

**Architecture:** 页面两ID进入批次预检/幂等请求，任务保存两侧ID/名称四列，Worker优先快照并复用21参数，Spark按完整任务身份取发布连接。配置默认连接不回写。

**Tech Stack:** Java17 / Spring JDBC / Spark3.4 / React+TypeScript / H2 / Vitest / Playwright.

**Spec:** `/Users/wangshanhe/.codex/worktrees/bd-import-retention-20261126/obsidian/01 Engineering/bd/批次发起选择数据库连接-系统设计.md` 及同目录数据模型/API三件套。用户于2026-11-30明确批准“没问题 继续”。本计划直接执行，不重复请求确认。

## Global Constraints

- 本次批次统一两侧ID，允许相同；不修改配置默认连接、业务SQL、字段、HASH/NULL规则或七天清理。
- TASK新增ORIGIN_DATABASE_ID/NAME、DESTINATION_DATABASE_ID/NAME，可空，旧数据不回填。双空回退，半快照明确失败。
- ALL/SELECTED/FAILED新请求必须传两ID；FAILED保留日期时点，统一来源快照预填且允许显式改选，旧未知必须选择。
- 21参数不追加，下标20仍为核验日期，实际凭据/SQL继续使用10..19。结果PK保持配置+日期最后成功一份。
- 等待/运行任务使用的实际连接不得通过管理台编辑；预检包含所选端点完整当前配置，API不得泄露凭据。
- 本机BES及htrunk8缺失，测试用local-servlet-tests/JDBC6.0.0；生产源码仍原BES及htrunk8，交付不含测试JAR/现场配置。

## Review Focus

- ID相同但端点被编辑：提交必须陈旧；网络同请求重试不得多建（Task2）。
- 默认连接失效但本次选择有效：应校验所选而非错误默认（Task2/3）。
- 单侧快照缺失：执行和展示都不得悄悄拼接默认值（Task1/3）。
- 来源历史未知或部分任务丢失：不预填或推测原连接（Task2/4）。
- >100连接、分页失败、选择变化：完整可选且旧预检/幂等身份失效（Task4）。

### Task 1: Shared schema and execution records (root)

**Files:** Task.java, task/TaskDatabaseContext.java; sql/add_bcomp_task_database_context_{new,gdb}.sql, create_bcomp_{new,gdb}.sql; service legacy-schema.sql and NewSchemaTest/TaskDatabaseMigrationTest.
**Interfaces:** Task retains 5-arg constructor and adds nullable Long originDatabaseId,String originDatabaseName,Long destinationDatabaseId,String destinationDatabaseName. TaskDatabaseContext adds nullable String contextSource and retains 4-arg constructor. SQL column names exactly Global Constraints.
- [x] Write and run RED migration tests applying to populated old task table, preserving rows and nullable legacy fields; GDB/PG mode. Test new full schemas.
- [x] Implement four nullable columns and DTO compatibility without changing task identity or 21 parameters.
- [x] Run migration/schema checks GREEN, commit task-owned files only.

### Task 2: Batch request, validation, snapshots and occupancy (backend delegate)

**Files:** batch/* DTO/service/repository/controller; database/DatabaseManagementRepository.java; BatchApiTest and DatabaseManagementApiTest or new targeted integration tests.
**Interfaces:** BatchRequest appends Long originDatabaseId,Long destinationDatabaseId (9-arg compatibility constructor only for existing internal call sites). BatchPreview/BatchSummary append TaskDatabaseContext databaseContext (compat constructors). PreparedItem gains effective connection context. Root supplies Task/schema/contextSource record.
- [x] Write RED API tests: missing/one/invalid IDs, override 3/4 instead of default1/2, same pair allowed, missing/default-invalid connections, chosen record mutation, idempotence, FAILED explicit override/unknown, endpoint occupation.
- [x] Normalize pair for every scope, validate actual effective connection records and hash them; persist four columns per task in original create transaction. No default-ID updates.
- [x] Add batch context computed from complete uniformly recorded task set, null if unknown/mixed/missing; existing counts stay unchanged. Include effective names in preview/create.
- [x] Extend waiting/running database inUse to actual task IDs, legacy both-null fallback; partial snapshot conservatively protects referenced/default IDs.
- [x] Run scoped backend tests GREEN. Coordinate Maven runs with root to avoid same target writes; report exact evidence, do not commit other owners' files.

### Task 3: Runtime and publisher identity (root)

**Files:** LegacyRepository.java, TaskWorker.java as needed; task/TaskManagementRepository.java and Service; Spark DailyResultPublisher.java/SparkHandlerTable.java and affected fixtures/tests.
**Interfaces:** Task from Task1; repository.sql(Task) chooses task pair over defaults but retains config SQL. Task API databaseContext receives full 4-part identity, uses contextSource TASK_SNAPSHOT/CONFIGURATION_FALLBACK. Production publisher uses context(Connection,String[] args), legacy overload permitted for old tests.
- [x] Write RED tests pinning chosen3/4 Worker arguments, restart claim, legacy fallback and half-snapshot failure.
- [x] Implement snapshot resolution in service execution/API; do not print secret values. Full task identity in context query.
- [x] Write RED real H2/Spark publication tests: default1/2 vs task3/4, assert actual counts and result identity for sampled/full modes, NULL-key regressions retained.
- [x] Implement context selection and update shared Spark fixtures for schema migration. Keep 21 parameter checks.
- [x] Run scoped service/Spark checks GREEN and commit root-owned changes.

### Task 4: Shared batch UI and end-to-end request checks (frontend delegate)

**Files:** compare-ui/src/api/types.ts; BatchCreatePage/BatchDetailPage/TaskDetailPage and tests as needed, components/DatabaseConnectionSelect.tsx; test/server.ts; e2e/management-console.spec.ts; existing styles only minimal consistent additions.
**Interfaces:** pair fields/contexts from Tasks1/2, GET databases pagination; contextSource optional for legacy response. ALL/SELECTED empty initial selection, FAILED uniform snapshot prefill via GET batch summary else required empty selection.
- [x] Write RED behavioral tests for both mandatory selectors, >100 choices, same ID, loading/empty/failure, pair in preview/create, invalidation/requestId and FAILED prefill/unknown.
- [x] Implement reusable searchable ID/name choice, query key ['databases','options'], complete paginated loading with explicit error states. Preserve current batch date/exclusion behavior.
- [x] Display direction and effective connection on preview/batch detail, task fallback label where applicable. Do not imply live connectivity checks.
- [x] Update affected UI/E2E fixtures to include real two connections/pair contexts, test actual request bodies and selection switching.
- [x] Run UI suite/build/E2E GREEN and report results, commit only UI ownership if requested by root.

### Task 5: Integration, verification, design sync and delivery (root)

**Files:** README/docs migration guide, plan checkboxes, canonical Obsidian three docs/overview/index/log, credential-free source ZIP in target.
- [x] Read combined diffs and run full service+Spark3.4 tests with 1 external DB skip allowed; UI suite/build/E2E.
- [x] Fresh whole-branch code review including actual selected endpoint, metadata consistency and DDL upgrade path. Fix actionable issues with meaningful RED/GREEN.
- [x] Document four-column migration and simultaneous service/Spark/UI upgrade, explicit old client requirement, no config/env changes and result overwrite boundary.
- [x] Sync approved design status/implementation evidence through isolated clean vault and non-force push per its rules (vault e837dcb on main).
- [x] Commit all verified application changes; build source ZIP embedding fresh UI, include upgrade steps, check exact source identity/CRC/hash and exclusion of runtime credentials/targets. Regenerate at the final documentation commit so SOURCE-COMMIT.txt matches the delivered source.
