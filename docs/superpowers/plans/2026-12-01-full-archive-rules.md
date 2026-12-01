# Full Archive and Difference Rules Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [x]`) syntax for tracking.

**Goal:** 独立完整全量差异按运行保留七天，多SQL规则在存档上过滤并生成可审计的独立版本。
**Architecture:** 复用winner原子发布，stage增加完整两侧JSON数组，正式archive与daily/stage独立；服务流式编译SQL条件处理，FIELD/ROW动作及命中去重，原始结果不改。归档查询/回查/导出及清理由root，规则引擎与API、Spark、UI分开负责。
**Tech Stack:** Java17/Spring JDBC/Spark3.4/React/JSQLParser4.9/H2/Vitest/Chromium.
**Spec:** `/Users/wangshanhe/.codex/worktrees/bd-import-retention-20261126/obsidian/01 Engineering/bd/全量差异存档与规则过滤-系统设计.md`及数据模型/API。用户于2026-12-01明确“没问题 继续”，方案已批准；BASE23d2fff，继续已授权main同步及源码ZIP交付，不重复请求批准。

## Global Constraints

- 正式FULL_ARCHIVE与RESULT_NEW同列、PK RUN_ID，另LAST_FILTER_ID可空；FULL_RECORD PK(RUN_ID,DIFF_NO)，完整ORIGIN_ROW_JSON/DESTINATION_ROW_JSON数组与queryContext.fields有序一致。SQL NULL=缺侧、数组null=真实NULL。新stage两列。正式表不依赖daily或临时stage FK。
- 多run保留七天原PUBLISHED_AT，规则不续期，GET/apply主动拒绝到期数据，定时与Axon导入清理复用。任务/批次/规则定义绑定保留。旧抽样30天不改；旧full无完整存档不伪回填。
- 新full只写正式表，daily明细/回查路由archive，旧DTL兼容；原始TASK/每日统计/原始Excel不重写。nullable multiset key用businessKey不是内部group identity。
- FIELD默认仅豁免type4目标字段，其他保留；ROW显式整行排除支持2/3/4。多规则独立用原始值求值，并集去重，只有TRUE命中。SQL条件AST白名单，不执行用户SQL/不连接源库。
- 数值BigDecimal精确，不转double；字符串显式CAST后做数值。除法非终止结果/除零/非法转换让整版本失败；ROUND/DECIMAL(p,s)显式HALF_UP，CASE/COALESCE惰性，SQL三值逻辑。条件8192字符/1024节点/64深度，precision与abs(scale)<=4096。
- 规则保存/运行时字段及绑定验证，optimistic VERSION。apply冻结完整规则，稳定幂等requestId；成功后更新LAST_FILTER_ID，失败事务回滚所有派生数据。每规则命中可重叠，hitRow/excludedRow去重，精确字段/组合从剩余字段重建，不能从旧Top127反推。
- 批量逐run独立结果COMPLETE/SKIPPED/FAILED，派生请求键稳定，同内容重试不重复。共享规则绑定不设CONF外键，导入不丢规则。8张新表schema以root SQL为准确接口，API驼峰字段精确见canonical。
- Ownership: root sql/docs/vault/全部现有service result+config-cleanup、archive新类及archive tests/legacy-schema；规则agent仅新service filter/**及其tests；Spark agent仅compare-spark；UI agent仅compare-ui。Maven service单writer协调，Spark与Node独立。不要提交他人文件或改CLAUDE。

## Review Focus

- 长值/相同/忽略字段必须完整保存；同日替换或stage清理不影响先前run。
- 字段豁免不吞其他差异，重叠规则/NULL/CAST/条件UNKNOWN及解析失败准确且原子。
- 规则改删后旧版本可读，网络重试与同秒latest准确；批量部分失败不误报全部成功。
- 七天边界、旧业务日期新发布、规则不续期、定时/导入与过滤/新发布锁序及级联。
- 新full daily查询、历史版本DB回查、统计导出、旧DTL和旧接口测试保持一致。

### Task 1: Root schema/archive APIs/retention/integration
**Files:** sql/{create,add_bcomp_full_archive_filters}_{new,gdb}.sql; compare-service/result/FullArchive*, existingDailyResultRepository/RecordQueryService/Controller, configuration/ResultHistoryCleanup+Summary, test legacy-schema/NewSchemaTest/archive tests; docs/vault/delivery.
- [x] Define8newtables+stage2rawcols in fresh and additive dialect scripts; canonical approved design.
- [x] Write meaningful RED archive/API/cleanup tests; implement run list/detail/differences/patterns/filtered view and archive current-record query adapters, filter statisticsExcel export.
- [x] Fixed seven-day scheduled cleaner and same import cleaner, preserved tasks/rules/old daily/new publish lock order, migrateH2testschema/compat fixtures, GREEN targeted tests.
- [x] Combined fullservice/whole-change review/fix and docs sync. Authorized main fast-forward and credential-free sourceZIP follow the implementation commit; SOURCE-COMMIT.txt and the external delivery verification receipt record the final identity. No actual intranetdeploy.

### Task 2: Spark complete raw staging and independent publish
**Files:** compare-spark only.
**Interfaces:** stage ORIGIN_ROW_JSON/DESTINATION_ROW_JSON nullabletext; FULL_ARCHIVE has RESULT_NEW columns plusLAST_FILTER_ID defaultnull; FULL_RECORD exactDDL. append raw arrays with backwardcompatible overload; DIFF_NO winneroffset+local_no. Daily full counts remainallcounts but nofullDTL rows.
- [x] RED full/sample, long/null/multiset/rawignored fields, same-daytworuns, failedattempt/publishrollback/stagecleanup integrationtests.
- [x] Implement complete raw payloads and archive atomicpublish, preserveallcomparison/21args/sampled paths. Update priorfulltestassertions to archive, no service edits.
- [x] Scoped GREEN+fullSpark3.4 and report exactevidence. No commit/push.

### Task 3: Filter engine/rule CRUD/apply/batch
**Files:** new compare-service/src/{main,test}/java/cn/sunline/tss/compare/filter/** ONLY, no existingresult/config/pom edits.
**Interfaces:** canonical API+DDL exact. Direct fixed-tableJdbc toarchive/filter tables; no dependency onrootarchive classes. FullHeader queryContext fields usesversion1/fieldsname,comparisonType/key etc, raw arrays positional. Preserve root responsibilities and serviceMaven scheduling.
- [x] Phase1 engine unit RED→GREEN, sole serviceMaven while root onlySQL/docs/tests. CompilewhitelistedSQL boolean expressions, immutabletypedcontext, exact/lazySQL semantics and strictunsupported/malformed cases.
- [x] Write Rule/API RED beforeimplementation (coordinate rootRED jointcompile checkpoint), thenimplement CRUD/validate/saveversion/bindings/applytransaction/streaming/chunkstats/patterns/hits/idempotence/latest/batchpartial outcomes.
- [x] Targeted GREEN afterrootarchive sourcecompiles, releaseMaven; root runscombinedfullservice once. Report logs/counts; no commit.

### Task 4: UI archive versions and SQL rule management
**Files:** compare-ui only.
**Interfaces:** exactAPIcanonical. GETfull-archives itemsDailyResult, GETexactDailyResult; differencesDailySamples; pathsquerycontext/recordquerysamewire with basepath override; filterSummary/ruleDTO/batch response exactcanonical.
- [x] RED browser behavior forfull versions/raw-vsfiltered/partialfield/fullrow/multirules/batchselection/rulebindings/SQLvalidation/7dayexpired/currentDBquery/fullmode chooser/export link.
- [x] Newroutes/nav archive+rules, dailyfull link, perconfigsample/full editing existingAPI, defaultlatestfilter withrawtoggle, perrulehits andaccuratecounts/patterns, oldkey/SQL/DBqueryUI reuse.
- [x] FullUI/Vitest/build/Chromium and screenshotvisualQA, captureactualrequestbodies. No Maven/commits.

## Final implementation verification

2026-12-01：service460（459通过，原生GaussDB可选测试1跳过）、Spark3.4共121通过、UI148单测/Chromium33/生产build通过、脚本8通过。真实H2两种方言串通规则保存→应用→存档明细/组合→冻结规则删除后导出。独立分项与最终整体验证均通过；并发清理/读取快照、跨入口幂等冲突、版本清理后ID不复用、旧full来源、维护查询超时均已补RED→GREEN。现场BES/原生厂商库与内网部署未执行。
