# Per-configuration Full Difference Tables Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development. Steps use checkbox syntax for tracking.

**Goal:** 全量配置自动创建独立物理差异表，同配置多RUN保留最近7个自然日，只删过期记录。
**Architecture:** 归档头存RECORD_STORAGE_VERSION0旧共享/1专表，按正稳定配置ID派生TSS_BCOMP_FD_<id>。统一JDBC DDL工具独立autocommit建表，服务保存/导入/复制/启动扫描与Spark执行前兜底；既有原子发布、完整原值、版本过滤保持。专表RUN_ID外键级联头，动态DDL不进入业务事务。
**Tech Stack:** Java17/JDBC/Spring/Spark3.4/React/build-helper3.4.0/H2.
**Spec:** isolatedvault 01 Engineering/bd/全量差异存档与规则过滤-{系统设计,数据模型,API接口}.md，2026-12-01用户修订；HEAD8878561。用户明确保留今天及前6个自然日的多次运行，不清空未过期旧记录。

## Global Constraints
- 同业务表不同配置各自专表，正ID固定生成SQL标识符，不接受自由表名。旧header默认storage0读共享，新header明确storage1读专表；只改变archive头，不改变daily镜像字段33。
- shared/src/main/java/cn/sunline/tss/compare/storage/FullSampleTables.java直接编入service/Spark：tableName(long),recordTable(long,int),ensure(Connection,long),ready(Connection,long)。严格编号/版本，ensure要求autocommit并验证现存列/PK/FK，支持PG/Gauss/GDBMySQL并发幂等建表，专表FK RUN_ID→FULL_ARCHIVE ON DELETE CASCADE；保留表结构及七日内多run。
- DDL必须业务事务之外独立连接执行；保存/导入已提交后建表失败返回saved+warning，不伪报回滚。Spark在实际读取/暂存前准备，失败不发布任何新结果。配置保存/复制/导入、启动全量扫描均自动检查。无每配置手写DDL。
- 所有正式读、过滤、DB回查、导出、清理按header路由，保留旧共享与旧DTL兼容。完整原值/大字段/NULL/键/获胜attempt/原子提交/冻结版本/幂等/快照一致性保持。
- 全量cutoff=LocalDate.now(clock).minusDays(6).atStartOfDay()，严格PUBLISHED_AT<截止删除；原始发布日期而非业务日期、规则不续期。服务读与过滤同步该边界。普通抽样/legacy导入rolling7days不变，ResultCleanupSummary追加fullArchiveCutoff原cutoff语义不变。
- PG清运行SQL改DELETE归档头级联动态子表，不能TRUNCATE其头；新旧增量与fresh同步storage列。基础元表只需统一升级，动态差异表自动。
- GET /api/configurations/{index}/full-sample-storage 与 GET /api/full-archives/{runId}/storage 返回{full:boolean,tableName:string|null,ready:boolean,message:string|null}。页面显示实际表/就绪状态/7自然日，旧archivestorage显示共享。
- Owners root SQL/shared/build/packaging/new storage tests/docs; Spark agent compare-spark only; service agent existingservice production+tests except root storage tests; UI agent compare-ui only. ServiceMaven单writer协调，Spark独立。不得修改CLAUDE/主工作区。

## Review Focus
- 旧archive路由不能因当前配置改变/当前表存在而猜错；跨配置/run不串数据。
- MySQL隐式提交：建表不得切开原子发布/导入；并发自动建表和已存在错结构要有明确失败。
- 今天+前6天而非168h，旧业务日期新发布、自然日零点边界、只删除过期run及级联版本。
- 已有full配置、复制、脚本显式与省略full值均自动覆盖；失败warning准确、无源库扫描前DDL错误。
- cleanruntime脚本有动态FK仍可执行；独立模块构建和源码ZIP不漏shared来源。

### Task1 Root schema/shared/build
- [x] RED工具单元/两方言并发建表/错结构/autocommit拒绝/路由/级联测试。
- [x] shared工具与父buildhelper、fresh/archive增量与storage单列增量、清库脚本；GREEN；包包含shared，离线buildplugin说明。
- [x] 集成全套service/Spark/UI与独立审查修复；main与源码ZIP在实现提交后完成，以SOURCE-COMMIT及外部VERIFICATION为交付凭据。

### Task2 Spark
- [x] 先写RED：full专表自动创建、跨配置隔离、多RUN保留、旧共享兼容、失败保留旧数据、marker1冻结；更新既有full断言不伪造backfill。
- [x] driver读取full配置后独立autocommit准备；archive插入storage1，copyWinners使用helper派生专表；不变原事务和21参数。
- [x] targeted/fullSpark3.4 GREEN，报告，无commit。

### Task3 Service
- [x] RED完整路由/自动管理入口/自然日/旧shared旧DTL/导入rolling保持/DDL失败已保存warning/状态接口。
- [x] route结果/规则/回查/导出/清理；独立建表manager保存复制导入启动；metadatafixture新列；两cutoff与summary兼容。
- [x] targeted服务GREEN后rootfull；Maven独占协调；无commit。

### Task4 UI
- [x] RED配置/存档专表状态、自动创建提示、7自然日含义、ready失败和旧shared显示。
- [x] 接GET状态，保存全量后刷新状态，列表可识别full配置，归档原表名准确；全部保留规则功能。
- [x] Unit/build/Chromium GREEN、视觉验证、报告，无commit。

## 最终实施验证

2026-12-01：service485（484通过、现场Gauss可选1跳过），Spark3.4 verify123，UI155/Chromium36/build，脚本8通过。真实Connector/J utf8mb4 LONGTEXT元数据、H2两方言动态DDL/外键/回滚/多RUN与7自然日、Spring启动自动扫描、保存导入复制及告警均已RED→GREEN。新增构建插件在独立空仓库离线执行add-source成功，源码包补齐固定运行依赖/父POM，非完整Maven缓存。旧共享/DTL保持兼容，无每配置DDL，无实际内网部署。
