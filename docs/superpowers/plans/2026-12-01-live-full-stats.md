# Live Full Difference Statistics Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development. Steps use checkbox syntax.

**Goal:** 全量按配置专表作为差异事实来源，当前忽略SQL自动实时生效，统计/明细/组合/导出同修订；非全量前后端禁止配置忽略SQL。
**Architecture:** 复用ArchiveFilterPass物化自动规则指纹版本（无规则也物化0规则），从专表扫描得到original和remaining，不信冻结差异头/字段缓存。CurrentDifferenceView固定run/revision/filterId，自动请求保留命名空间且不更新手动LAST_FILTER_ID；保留原始和手动审计。原任务状态和两侧输入量仅标执行快照。
**Tech:** Java17/Spring/JDBC/JSQLParser/React/Node22/H2.
**Spec:** canonical isolatedvault 01 Engineering/bd/全量差异存档与规则过滤-{系统设计,数据模型,API接口}.md updated05516b3 BEFOREcode，BASE85e3f73。User明确perCONFIG隔离、FULL统计fromFD、实时忽略、非FULL不能配。7自然日多RUN不变，无DDL/Spark/共享结构变更。

## Global Constraints
- current实际表必须storage1的TSS_BCOMP_FD_<positiveconfigId>，同业务多个配置独立；storage0/DTL标历史unsupported实时但既有历史视图可读。
- CurrentDifferenceView JSON exact: state READY|UNSUPPORTED|FAILED,runId,tableName?,ignoreSqlAllowed:boolean,message?,errorCode?,revision?,summary?:FilterSummary. READY必须summary且summary.filterId（0规则也有）；summary original/remaining/fieldCounts/rules/ruleHits均从实际专表，revision按当前资格和排序完整启用绑定规则冻结计算。
- GET /api/full-archives/{runId}/current?original=false；original=true0规则。新DailyResultSummary追加nullable current保留现构造兼容；GETresults/archive list/exact补FULLcurrent。旧快照差异字段不作为live回退。过期不可0伪装；失败stateFAILED summarynull，旧共享stateUNSUPPORTED原因明确。
- 不依赖LAST_FILTER_ID自动生效，自动版本不能移动该手动指针。自动requestId保留外部不可提交前缀，与manual/batch隔离，公开filterId仍随机；同指纹重试不重复，规则改删/启停/绑定变更指纹变；计算后新快照核验当前指纹，重试一次或清楚冲突，不返回旧规则结果冒充新规则。
- Auto0规则用原始FD完整数组/字段定义，现代Spark必有字段快照。实际orig数量不与冻结头核对报错，而填实际扫描数。两侧总量、原匹配量保留执行时快照，不把单边排除计成两侧一致，不改原任务状态/原始记录。
- 后端先关闭原始RR事务再自动写/读新版本，避免父快照看不见新物化结果。计数/分页/字段组合/export必须共用同filterId；record-query追加可选filterId严格同run完整版本，default投影保留键+剩余字段；已排除/原始/单侧按适用原投影，allFields物理全列不变。旧请求无filterId兼容。
- 每日export默认mode=current，mode=original明确原始；现代FULL不能被旧FIELD_COUNT/FIELD_DIFF缺失或错误阻断，全部由专表版本；保留旧抽样/共享回退为明确历史原始口径。归档export明确filterId则固定版本，否则默认current，original=true零规则。新版Excel含统计口径/run/revision，旧全sample export可保持3sheet兼容。
- fullOnly候选在服务端分页前BCOMP_TYPE2 AND BCOMP_SAMPLE_LIMIT=-1过滤。validate/create/update任何绑定非FULL422 RULE_REQUIRES_FULL_SAMPLES。旧非法绑定可get/delete/unbind（新保存仍只允许FULL）。有任意绑定含停用时配置降级非FULL409 CONFIGURATION_HAS_IGNORE_RULES；Axon显式降级在事务内拒绝回滚，省略值保留原-1；删配置旧绑定仍可留但不活动。
- Rule写与模式修改对目标配置行按ID排序加锁保证跨连接原子，不仅JVM锁。自动读取冻结快照/写版本可复用既有archive锁与七日保留，raw数据不修改。
- UI默认当前规则而非最新manual子集，当前/未忽略原始/manual历史可切；失败/重算中不用旧数当当前。所有差异行数/字段量来自current.summary。输入量label核对时总量。工作台/批次/任务原结果标原始执行结果，与行差异量区分不改历史。
- Owners backend agent ALL compare-service incltests/Maven；UI agent ALL compare-ui；rootdocs/plan/packaging/integration/review，不写service/UI生产，Spark/shared/SQL无须改。Mavenservice单writer。

## Review Focus
- 头44专表3、多配置同业务、旧字段缓存损坏：应实际FD计数且不串行/串表。
- rule编辑/删除/停用与自动计算并发、旧manual LAST指针不能污染current，无错误回退旧数。
- 0规则原始/条件无命中/字段局部豁免/ROW单侧/坏数值失败；页总量、图组、字段及导出同版本。
- 旧非法绑定清理、配置降级与新绑定/导入并发；普通样本完全不开放忽略条件。
- current失败时original仍可诊断，过期/旧共享有明确状态；全量DB默认投影随剩余字段。

### Task1 Backend (compare-service only)
- [x] Testsfirst RED current FD事实、自动规则指纹/并发、FullOnly资格/降级/导入、页面/export source不信头、record-query投影、原始/共享/过期。
- [x] 实现current服务/DTO与源于FD的自动版本，modeguards及fullOnly，所有results/archive API和export贯通；保留旧构造/API手动历史兼容。
- [x] targeted GREEN→full service singlewriter，复核启动bean/proxy/事务；报告backend-report.md，不提交。

### Task2 UI (compare-ui only)
- [x] RED 默认current计数/详情/pattern/export一致、新规则变更自动刷新、原始/history可选、nonfull禁配/非法旧绑定可移除、失败不旧数回退。
- [x] 实现exact DTO/API，当前默认规则、FullOnly candidate后端参数、字段回查filterId、输入量快照/执行结果labels。
- [x] Node22 unit/build/Chromium/截图GREEN，报告ui-report.md，不提交。

### Task3 Root integration/docs/delivery
- [x] 跟踪合同与测试来源，运行独立整体验证/修复；五项终审发现均关闭。
- [ ] 源码包嵌前端/离线依赖，Git/CRC/SHA验真，授权main推进，独立内网步骤；无实际内网部署。

## Final validation

独立终审通过：服务496项（495通过、1项现场Gauss测试跳过），UI161项单测与41项Chromium通过，固定Node22.14.0/npm10.9.2生产构建通过，发布脚本8项通过。Spark/shared/SQL无改动，未执行内网迁移或部署。五项回归覆盖首读取消、过滤版本回查、缓存到期、Axon类型降级和Excel原始口径。源码打包及远端提交按最终交付收据核验。
