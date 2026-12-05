# 全量存档入口与元库缺表排查

本修订补齐服务端的全量存档和差异规则页面入口。直接打开、刷新或书签进入 `/full-archives`、`/full-archives/<运行编号>`、`/difference-rules`、`/difference-rules/new` 和 `/difference-rules/<规则编号>` 应先加载管理台；对应 `/api/...` 继续返回真实API结果，未知API或静态文件仍404。

## 两种错误分别处理

- 地址栏 `/full-archives` 返回 `RESOURCE_NOT_FOUND`：旧服务遗漏页面入口转发，更新本修订服务JAR，已有前端资源随服务打包。未连接元库前也应能加载页面外壳。
- 日志 `Relation "tss_bcomp_full_archive_new" does not exist`：当前服务查询无法访问全量归档头。普通样本定时清理也引用它，尚未启用全量配置并不会避开这个结构依赖。这是既有全量存档升级前置，七自然日改动自身没有新增DDL。

## 先检查，再选增量

1. 在线执行只读排查，无需先停止服务。在与BD相同的数据库、用户及schema执行 `sql/diagnostics/check_bcomp_schema_upgrade.sql`，核对实际连接地址/端口、数据库名、`current_schema()`、用户、版本和 `SHOW search_path`；同名表可能在多个schema，不能只检查另一份表。
2. 先看不区分大小写的位置盘点，保留其中的实际名称与对象类型；再看27表状态与列异常。就绪判断按GaussDB/PostgreSQL无引号标识符解析的小写名称精确匹配，表必须为 `BASE TABLE`。清单依据最新完整建表脚本，只检查名称和可见对象类型，不代替列类型、约束、完整操作权限或分布式节点状态验证。

   | 状态 | 判读与下一步 |
   |---|---|
   | PRESENT | 当前schema可见的小写精确匹配基础表；仍须看列检查及实际访问情况。 |
   | CASE_MISMATCH | 仅看见不同大小写的表名或列名，例如带引号的大写对象；应用无引号SQL不会因此匹配。先由DBA核对命名与依赖，不要另建一套同名元数据。 |
   | WRONG_OBJECT_TYPE | 小写同名对象不是基础表，例如视图；先核对对象来源和依赖，不要当成基础表已就绪。 |
   | NOT_VISIBLE_OR_MISSING | 当前账号的information_schema中不可见或缺失。表/列目录均可能因权限过滤而无记录；先由DBA核对实际目录、schema/权限和引号命名，不能直接据此CREATE或ADD COLUMN。 |

   列检查只展开小写精确匹配的基础表，返回0行必须结合27表状态解读。位置盘点0行也不证明对象不存在。
3. 确认权限、位置和命名后，若实际目录确实缺失，选择已有增量；若基础表在CN已存在而DN仍报错，先按下节排查节点状态。确定需要迁移或替换服务JAR时，再停止新增任务，等待在途Spark结束并停止BD，备份元库和部署文件。
4. 按确认的实际缺失层执行现有GaussDB/PostgreSQL增量：

   | 缺失范围 | 已有增量 |
   |---|---|
   | 每日结果基础表/结果关联列 | `add_bcomp_daily_results_new.sql` |
   | 字段组合及折叠统计 | `add_bcomp_field_patterns_new.sql`、`add_bcomp_pattern_overflow_new.sql` |
   | 精确字段统计 | `add_bcomp_field_counts_new.sql` |
   | 全量运行/暂存/获胜分区三表及BIGINT样本列 | `add_bcomp_full_details_new.sql` |
   | 全量存档/过滤八表及RESULT一列、STAGE两列 | `add_bcomp_full_archive_filters_new.sql` |
   | 旧存档八表均已升级，仅缺存储版本列 | `add_bcomp_full_record_storage_new.sql` |
   | 任务连接快照四列 | `add_bcomp_task_database_context_new.sql` |
   | 重复键汇总、样本数和过滤统计八列及行数守恒约束 | `add_bcomp_duplicate_keys_new.sql` |
   | 记录回查快照/映射 | `add_bcomp_record_query_context_new.sql` |

   脚本均位于 `sql/`。直接依赖顺序是每日结果→字段组合/折叠→全量三表→全量存档八表。其他元信息、配置永久编号等缺列应按对应已有增量补齐，见[内网构建说明](intranet-build.md)。

   只执行尚未应用的增量。若部分表或列已存在，先按实际结构核对并仅补缺失语句，不能整包或整份重复执行；完整 `create_bcomp_new.sql` 用于空库，不用于覆盖已有库。

   新版 `add_bcomp_full_archive_filters_new.sql` 已包含 `RECORD_STORAGE_VERSION`，执行后不要再叠加 `add_bcomp_full_record_storage_new.sql`。历史数据无需清空。

## 日志带有 on dn_... 时

仅凭DN名称不能确认数据库节点不一致。先用相同连接/用户核对正确schema中是否存在应用无引号SQL解析到的小写基础表 `tss_bcomp_full_archive_new`。information_schema无记录时，先由DBA排除权限过滤、其他schema和带引号命名；实际目录确认缺失后，才按缺失迁移处理。

CN目录确有该基础表时，可用实际schema限定的低返回量只读查询复现，例如 `SELECT RUN_ID FROM tss.tss_bcomp_full_archive_new LIMIT 1`（将 `tss` 换为实际schema）。成功只代表这次执行成功，不证明每个DN都已访问；`WHERE 1=0` 可能被优化器消除，也不能用来证明DN关系存在。

若目录存在，但同连接仍报该表在某DN不存在，应把目录查询结果、完整错误、数据库/schema/search_path交给数据库管理员核查分布式表状态。此分支不应重复CREATE、DROP或直接操作DN系统目录，也不能仅凭“表存在”宣称数据节点已就绪。

## 部署与验收

本次页面路由修复只需更新服务及其内嵌前端，无新运行依赖或表结构改动。若现场同时跨越此前批次选库或全量发布升级，基础元库迁移和Spark作业包也须与版本配套；已有匹配Spark包可沿用。

结构补齐后重跑只读检查并启动BD。先打开根路径管理台，再直接打开/刷新全量存档和差异规则地址，检查API和定时日志；用小配置验收。普通/全量样本仍按今天及前六个自然日，任务批次历史保留。
