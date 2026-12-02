# Unified Seven Natural Day Retention Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development. Steps use checkbox syntax.

**Goal:** 所有已发布差异样本统一今天及前6个自然日，覆盖定时、导入和到期读取。
**Architecture:** service内集中固定七自然日策略（Clock可测），FULL原公共cutoff兼容委托；普通样本读取投影过期、legacy可靠判定共用；现有清理事务/范围及统计历史保留。
**Tech Stack:** Java17/Spring/JDBC/H2/React/Node22.14.0/npm10.9.2。
**Spec:** isolatedvault /Users/wangshanhe/.codex/worktrees/bd-import-retention-20261126/obsidian/01 Engineering/bd/全量差异存档与规则过滤-{系统设计,数据模型,API接口}.md与Axon导入历史结果七天保留三件套，实施前提交c20ea40。基线5e97cf8，隔离codex/unified-seven-day-retention。用户明确要求统一修改，既有main同步和源码ZIP交付授权沿用。

## Global Constraints
- 固定7自然日cutoff=LocalDate.now(clock).minusDays(6).atStartOfDay()，服务时区，严格publication<截止过期，等于截止保留。按发布时间，不按业务日期；午夜跨月/闰年/时区可测。
- 普通DTL、FD、旧共享FULL_RECORD同策略；旧BD_DIFF_RETENTION_DAYS及compare.result.retention-days保留在现场也不影响7日/不解析旧值；无新增DDL/必填配置/依赖/Spark/shared变更。
- 定时普通只清DTL、样本数归0、持久过期，保留RESULT/FIELD_COUNT/差异统计；导入仍清旧普通汇总+字段/样本，scope不变，同cutoff/fullArchiveCutoff，事务失败全回滚。FULL头/过滤派生级联不变，保留专表结构；不删TASK/BATCH/BATCH_ITEM/配置/规则绑定。
- legacy无RESULT_DATE按所有精确三元组相关任务可靠终态3/4/5且严格有效14位END_DATETIME均<截止才清理，定时和导入共享，孤立/不可靠/任一重复任务保护整组。不能按业务日期猜测。保留4096坏时间failclosed或等价严格保护。
- 无需等待小时清理：每日list/exact普通摘要派生detailsExpired=1及三类sample=0，原始业务计数保留；differences到期200空items,total0和过期summary；field-patterns保留统计但sampleCount=0。context保留冻结SQL/keys但available=false，recordquery查前和返回前均用当前时钟拒绝过期RESULT_EXPIRED且不开库/不返业务值。
- 旧tasks differences同样过滤到期，带RESULT_DATE的现代DTL必须依对应daily发布时间与持久过期标志，不能被旧路由绕过；legacy按相同可靠身份规则过期返回空页。任务summary与database-context历史仍可读。保持业务键/类别筛选及分页。
- UI普通到期后不再请求明细/组合、关闭在途/打开回查、隐藏缓存业务行与分页，保留执行统计及可复制冻结SQL；一般过滤错误不误判为过期；FULL既有行为不回归。
- Owners Task1 backend ALLcompare-service含application.properties/tests/Maven；Task2 UI ALLcompare-ui + config/bd.env.example + README/docs迁移，不跑Maven；rootcanonical/plan/review/Git/packaging。两个owner无共享写路径，可并行。

## Review Focus
- 旧env30、旧property非法值不应延长保留/阻止启动；午夜/闰年/时区与等于截止正确。
- 过期标志仍0时所有新旧入口不泄漏样本，DB回查运行中跨午夜返回前再次拦截；统计/冻结SQL仍可见。
- legacy重复身份/不可靠日历/孤儿保护，周期无导入也可清；modernDTL旧任务接口依据publication。
- 发布/导入/清理锁序、候选消失、legacy故障隔离、导入失败回滚；任务批次/规则不删。
- 普通统计导出与FULL实时规则/七自然日多run仍正确，前端缓存和未返回请求到期不会恢复旧行。

### Task 1: Backend uniform policy and access
- [x] RED：固定Clock边界/旧属性、定时和导入同截止、普通虚拟过期/零样本/保留统计SQL、DB查前后/跨午夜、legacy定时与旧任务旁路、保护/回滚。
- [x] 最小实现集中策略与共享legacy判断、所有清理/读取路径；保持上述HTTP/事务/存储合同，不改UI/shared/Spark。
- [x] GREEN targeted后单writer全服务；JBR17、Gauss6.0.0、local-servlet-tests；报告backend-report.md（RED/GREEN命令日志、文件、计数、风险），不提交/不派子代理。

### Task 2: UI, configuration and intranet docs
- [x] RED：普通READY明细→到期summary时停止样本/组合并关闭回查/不显示缓存，统计/SQL仍可读；导入文案和截止统一。
- [x] 实现普通过期门禁，旧任务空态七自然日说明，导入确认和结果自然日文案；移除env可调含义，更新README及migration/full-archive-rules/axon-import-seven-day-results/intranet-build/sample-record-query相关当前说明，不改历史plans。
- [x] 固定Node22.14.0/npm10.9.2 unit/build/相关Chromium及必要截图；报告ui-report.md，不提交/不派子代理。

### Task 3: Root review and delivery
- [x] 验证报告/实际日志，独立规格与质量+全变更评审，修复所有实质发现。
- [ ] canonical证据提交推送；源码含最新前端，Git/字节/CRC/SHA/离线依赖验真，授权main同步与内网步骤交付。无实际内网执行。

## 最终验证

独立规格与质量审查通过，3项发现均修复并有RED→GREEN证据。JBR17服务528项（527通过、1项现场Gauss连接测试跳过），固定Node22.14.0/npm10.9.2前端165单测/46Chromium/生产构建通过；发布脚本8项通过。Spark/shared/SQL未修改，无新增DDL/必填配置，尚未执行内网部署。最终源码包与main提交按交付收据验真。
