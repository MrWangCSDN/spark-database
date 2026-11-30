# Sample Record Query Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 样本主键字段和值对应、单行DB只读查询、全字段主表物理列、核对SQL展开复制。
**Architecture:** Spark冻结执行SQL/字段/原始键与连接指纹，服务按runId和sampleNo取可信样本后只读有界查库；页面按差异类别显示单/双库。复杂SQL物理主表映射由可选配置显式指定。
**Tech Stack:** Java17/Spring JDBC/Spark3.4/React/TypeScript/H2/Vitest/Playwright/JSQLParser4.9(service only).
**Spec:** `/Users/wangshanhe/.codex/worktrees/bd-import-retention-20261126/obsidian/01 Engineering/bd/差异样本记录回查-系统设计.md`、数据模型、API三件套。用户明确全字段=主表全部物理字段；仅xxx存在只查单侧。BASE a5b312f。继续已授权实现/main同步/源码ZIP交付。

## Global Constraints

- JSON wire contract exact in canonical system design. QUERY_CONTEXT_JSON version1, fields ordered, positions1based; side source/date-expanded sql/endpointFingerprint/columns(label,jdbcType,typeName)/optionallookup.
- Type4样本额外保存完整queryFields数组和queryFieldsAvailable，不受展示截断影响；字段名总量超过64KiB时标不可用，默认查询明确报错，物理全字段仍可用。
- Endpoint fingerprint SHA256 UTF8 driver+'\n'+url+'\n'+user, no password. DETAIL_JSON keys exact named/raw-side structure; rawKeysAvailable flag,16KiBrawbudget; old results no historical guessing.
- Type3onlyorigin,type2onlydestination,type4both. Defaultfalse query originalSQL projection keys+diffs(type4)/configured fields(2/3); true physicalmain t.* by same raw key. Never remove key WHERE filters.
- Query service accepts only version,type,sampleNo,allFields; no clientSQL/key/column inputs. Typed binding/NULL IS NULL, safe read-only transaction, bounded100rows,1MiB,16KiBcell,1000columns,10squery/15stotal/4concurrent. Return independent side statuses.
- Physical lookup optional recordQuery config {origin?:{table,keys:{field:column}},destination?:same}. Explicit full key coverage/identifier validation; otherwise AST only auto-resolve unambiguous single-table direct key columns. No regex guessing from sourceTableName. Unsupported customSQL disables lookup, never breaks Spark comparison.
- Header SQL is date-expanded SELECT * FROM source labelled核对SQL来源, not every HASH partition JDBC statement. Source snapshot plus key metadata immutable perrun, original conditions retained in config/export metadata.
- New nullable columns only RESULT.QUERY_CONTEXT_JSON and TABLE_SQL.RECORD_QUERY_CONFIG (TEXT/GDBLONGTEXT), no destructive migration/backfill. Service+Spark+UI upgrade together,old results rerun for trustworthyquery.
- Own files disjoint: root sql/docs/vault/packaging; backend allcompare-service inclschema/tests/pom;Spark allcompare-spark inclfixtures/pom;UI allcompare-ui. Parallel independent builds never share target. No root code edits in delegate ownership.

## Review Focus

- Trimmed/numeric canonical keys differ from raw on each side: correct record must be queried, no normalized setString fallback.
- JOIN/aliases/omitted physicalcolumns: allFields must retrieve omitted main table columns or give mapping-required, never outerSELECT*pretending physicalall.
- run overwritten/sampleexpired/endpointedited => explicit rejection; no live currentconfig SQL substitution.
- Single side mode must not even open opposite DB; one side timeout must preserve other's successful data.
- UnsupportedSQL/maliciousSQL/NULLkeys/multiple rows/hugecell/copyHTTPfallback bounded and read-only; oldAxon import/legacyfingerprints/configcopy unchanged.

### Task 1: Schema and delivery (root)
- [x] Add additive two-column migrations/new+gdb full schemas; preservation/schema behavior tests owned backend.
- [x] Complete independent review and regression fixes, sync canonical vault, and audit source ZIP against git source/UI/CRC/SHA with curated offline dependency. Final delivery regenerates the archive at this bookkeeping commit and confirms normal main push/remote SHA. No actual intranetdeploy.

### Task 2: Spark immutable query context and sample keys
**Files:** compare-spark only. No service/sql/rootpom edits.
**Interfaces:** exactJSON fromspec. Extend publisher Context with optional queryContextJson retaining constructors; production capture after date replacement+both QueryFieldResolver metadata; write QUERY_CONTEXT_JSON atomically in same run. Read optional RECORD_QUERY_CONFIG at start. SampleRow adds keys/rawKeysAvailable; SampleRow.of old constructors compatible for fixtures, production allsample/full paths fillkeys. Raw budget does not truncate into validquery. Do not serialize credentials. Endpoint hash exact global.
- [x] RED meaningful tests frozenSQL/fieldorder/positions/types/labels/rawkeys vs normalized/NULL/onlysides/full/sample/metadataedits/oversize.
- [x] Implement metadata snapshot and samplekeys without comparison semantics/hash changes; update Sparkfixtures for newcolumns.
- [x] GREEN targeted and fullSpark3.4 suite, report command/logs/counts; no serviceMaven/no commit.

### Task 3: Backend snapshot API, physical lookup and bounded execution
**Files:** compare-service only inclpom/JSQLParser4.9, configuration DTO/repository/editor API validation, result querycontroller/services/repos andtests/legacy-schema.
**Interfaces:** TableSqlConfiguration adds recordQuery optional typed structure (keep4arg ctor), DB RECORD_QUERY_CONFIG nullableJSON. GETquery-context and POSTrecord-query exactspec. Samples addsampleNo. SnapshotJSON exactTask2, direct persistedfixtures usable beforeSpark finishes. GETsafecontext omits fingerprints/rawcredentials. ResultAPI summaries/export unchanged.
- [x] RED HTTP + realH2 external DB tests: type3/2single connections;type4both;physical hidden column/allfields;JOINS/alias/directkeyauto/manualmap;rawspaces/numbers/NULL;versionexpired;endpointchange;historic unavailable;SQLinputrejected;readonlywriteattempt;limits/timeouts/cleanup;mappingCRUD/copy/oldAxonimport.
- [x] Implement trustworthy sample loading, AST restriction/lookup resolution, parameterized key query/read-only bounded runner, safeper-side statuses; no DB transaction held acrossexternalqueries. Service context model parse validates version/keys/types.
- [x] GREEN targeted/fullservice withexisting local-servlet-tests/JDBC6.0.0; preserve oldhash tests; reportcommands/logs. No SparkMaven/no commit.

### Task 4: UI keys, record-query modal, SQL views and mapping config
**Files:** compare-ui only.
**Interfaces:** spec querycontext/recordquery/keys/sampleNo, optional recordQueryconfig. API types backwardcompatible olddetail no keys/no sampleNo =>legacydisabledbuttonreason. GETcontext needsversion, modalPOST bodyversion/type/sampleNo/allFields.
- [x] RED UI/e2e names-values alignment, onebuttonperrow, type3/2singlepanel/type4two,allfieldsdefaultfalse→truephysicallabel,readonlySQLcopyexpand,legacyreason/loading/failure/replaceversion/mappingconfig.
- [x] Implement DBeaver-like readonly grid withrow numbers/stickyheaders/scroll/NULL; perrowDBquery, checkboxnewopen resetsfalse, truequeriesautomatically, noSQLeditor. Mainheader replaces scope with two frozenSQL views. Querycurrentrecords notice. Configoptional physicaltable+allkeycolmaps separate sides, defaultsauto. Clipboard fallback for HTTP.
- [x] GREEN fullUI/build/e2e with actualrequestbodyassertions; reportlogs/counts,no Maven/no commit.
