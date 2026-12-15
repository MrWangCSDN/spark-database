# 内网源码构建说明

## 源码包内容

源码 ZIP 只包含后端 `compare-service`、Spark 作业 `compare-spark` 及构建/部署文件，包含共享JDBC源码 `shared`，不包含 `compare-ui` 工程。前端已在外网构建，并直接放入 `compare-service/src/main/resources/static/`；内网 Maven 会将这些静态资源打入后端 JAR 的 `BOOT-INF/classes/static/`。使用下文的跳过参数时，无需安装 Node/npm 或重新编译前端。如需修改前端页面，须回到含 `compare-ui` 的完整工程重新构建并生成源码 ZIP。

源码包不包含 `.git`、`compare-ui` 源码、`node_modules`、`target`、本地数据库配置、密码或完整依赖缓存；仅提供下述精选离线补充。`SOURCE-COMMIT.txt` 记录打包提交，ZIP 旁的 `.sha256` 文件用于传输校验。

## 本次升级，导出 TSS 配置前全量校验

已能使用当前「导出 TSS 配置」和「保存配置」的环境，本次只需更新带管理台的 BD 服务。无需执行数据库脚本、替换 Spark 作业或重新导入 Axon 配置。

1. 用 JDK 17 在解压后的源码根目录构建。保留现场使用的 Spark 版本参数、BES 和 JDBC 依赖，在 Maven 命令中跳过前端安装与编译。以下命令适用于工程默认 Spark 版本，现场为 3.4 时追加 `-Pspark-3.4`。

   ```bash
   mvn -pl compare-service -Dskip.installnodenpm=true -Dskip.npm=true clean package
   ```

2. 选在没有运行中任务时按现场流程停服，备份现有服务 JAR，使用 `compare-service/target/compare-service-1.0.0-SNAPSHOT.jar` 替换原服务包，保留外部配置并重启。浏览器刷新后，在「核对工作台」点击「导出 TSS 配置」。
3. 服务会对每条库表配置的两侧业务库执行 EXPLAIN 并读取表结构，确认连接具备相应权限。未通过时下载清单，修正后点「重新校验并导出」。全部通过才会下载 SQL。详细操作见 [处理校验清单](../../README.md#导出-tss-配置前处理校验清单)。
4. 需要回退时停服、恢复备份的服务 JAR 后重启。导出校验不写入配置，配置人员另行保存的修改会保留。

## 全量归档外键校验修复

生产任务在 `PREPARE_FULL_STORAGE` 报 `ARCHIVE_FOREIGN_KEY` 时，PostgreSQL/GaussDB 版现在通过元库连接的搜索路径解析差异专表和归档头表，按实际对象验证单列 `RUN_ID` 外键及 `ON DELETE CASCADE`。已有归档结构的环境可以直接升级程序。

用现场 Spark 版本和企业依赖重新构建，按现有发布流程同步更新 BD 服务 JAR 及实际 `app_resource` 指向的 Spark 作业 JAR。升级后在核对配置页检查失败配置的全量存储状态，显示“已就绪”后重跑对应失败项。

### 查看归档校验的异常堆栈

在配置页面点“重查状态”会触发 BD 服务检查。Spark 的全量任务在 `PREPARE_FULL_STORAGE` 阶段单独检查。两端的诊断日志都带 `archiveStorageCheck` 和配置编号。下面的命令显示配置 150 的记录及其后 45 行堆栈。

```bash
grep -h -A 45 'archiveStorageCheck .*bcompIndex=150 ' logs/bd-console*.log
```

`component=service operation=status` 表示配置页或存档页的在线状态检查，`operation=prepare` 表示服务准备专表。发生异常时，`result=ERROR` 记录 SQLSTATE、可用的驱动与连接信息，以及异常类型和堆栈。正常判定为未就绪时，`result=UNREADY reason=TABLE_NOT_VISIBLE` 表示该连接未找到专表，`reason=QUERY_INDEX` 表示查询索引缺失或其列与顺序不符。此类结果没有异常堆栈。

`component=spark` 的事件带 `runId`、`applicationId` 和配置编号。启用 `spark.log.flag=true` 的 client 模式可以在 BD 日志中查；单独收集作业日志时，到本次 Spark **Driver** 的日志文件检索同一关键字。Spark 成功时也输出一行 `result=READY`，方便和失败环境对照。

若 `storageCheck=ARCHIVE_FOREIGN_KEY mode=PG_CATALOG`，对照 `child`、`expectedParent`、`actualParent` 和 `fkCount`。原因码 `NO_FOREIGN_KEY`、`WRONG_PARENT`、`COMPOSITE`、`WRONG_CHILD_COLUMN`、`WRONG_PARENT_COLUMN`、`DELETE_RULE` 分别对应没有外键、父表不符、复合外键、子列不符、父列不符和删除规则不符。存在多条候选时，诊断展示一条有代表性的失配；任何一条满足全部条件即可通过。目录读取被拒等数据库异常保留原生 SQLSTATE。

堆栈保留类、方法、文件、行号和异常链。每个 JDBC 异常旁都有自己的 `sqlState` 和 `vendorCode`，便于区分最外层报错和驱动返回的底层错误。超过长度上限时日志会标出截断。如果命令显示的 45 行还没到 `Caused by` 或 `Next SQLException`，可打开原日志，从同一条事件继续向下查看。

## 内网构建前置条件

| 依赖 | 要求 |
|---|---|
| JDK | 17；不要使用本机默认 JDK 25 构建当前 Lombok 版本 |
| Maven | 3.9 或更高版本 |
| Maven 仓库 | 内网 Nexus/Artifactory 必须代理或预置 Spring Boot 3.3.10、Spark 3.5.3、Jasypt Starter 3.0.5、BES Lite Starter `bes.springframework.boot:bes-lite-spring-boot-starter:3.x-11.5.0.004`、前端 Maven 插件、JDBC 驱动及全部传递依赖。导出报表需要 `org.apache.poi:poi-ooxml:5.3.0` 及其传递依赖。还要预置 `org.opengauss:opengauss-jdbc:6.0.0-htrunk8`，Spark 3.4 现场需预置该 profile 的 Spark 3.4.0 和 Jackson 2.14.2 依赖。BES 与该 openGauss 版本由企业制品库提供 |
| Node/npm | 使用预编译前端的构建命令时不需要；只有在内网修改并重编前端时，才需 Node `22.14.0`、npm `10.9.2` 和锁定的 npm 包 |
| 构建资源 | 建议至少 4 CPU、8 GiB 内存和 5 GiB 可用磁盘 |

源码 ZIP 的 offline-maven 补充官方 JSQLParser 4.9 和 build-helper-maven-plugin 3.4.0 的运行依赖/父POM，不含完整 Maven/npm/Node 依赖，因此只有在上述内网镜像齐全时才属于可构建包。完全隔离且没有依赖镜像的环境不能只靠该源码 ZIP 完成构建，需要另行制作依赖缓存包或在可信联网环境生成发布包。

## 推荐内网配置

在内网 Maven `settings.xml` 中把 Central 映射到企业 Maven 仓库。npm 使用企业 Registry：

```bash
npm config set registry https://your-internal-npm/repository/npm-group/
```

本源码 ZIP 不含前端源码；若需重新编译前端，请使用完整工程。Node 下载地址由 `frontend-maven-plugin` 使用。内网不能访问默认地址时，需要在企业制品库镜像 Node 官方目录，并提供插件对应的 `nodeDownloadRoot` 配置。

字段映射默认使用名称模式，配置 `FIELD_NAME` 与两侧 SQL 返回列名或 `AS` 别名按大小写不敏感方式匹配。SQL 列顺序可以不同，配置英文名必须唯一，缺列或返回重名列时任务失败；此模式忽略历史位置值。需要历史位置映射时，在部署 `config/bd.env` 中显式设置 `BD_FIELD_MATCH_BY_NAME=false`，两侧位置须为正整数且各自唯一。开关对应 `compare.field-match-by-name=${BD_FIELD_MATCH_BY_NAME:true}`。升级时同步部署匹配版本的服务、Spark 作业 JAR 和随服务打包的前端。

部署时核对最终生效的 `app_resource`，推荐值为 `${COMPARE_HOME}/jobs/compare-spark-1.0.0-SNAPSHOT.jar`。名称模式会在任务提交前检查这个实际 JAR 中的主类和 `QueryFieldResolver`，部署错误会连同路径返回任务详情。提交日志中的 `resource`、`sha256`、`fieldMatch` 及 Spark Driver 日志中的“作业类来源”用于核对实际执行文件。构建发布物应在项目根目录运行 `bin/package.sh`，该入口同时构建服务和 Spark 模块。

发布入口会先移除两个模块的旧目标 JAR，再校验本次 Maven 构建生成的 service 和 Spark 产物。使用 `-pl` 时需要同时包含 `compare-service,compare-spark`。这样可以防止单独构建一个模块时沿用另一个模块目录中的旧 JAR。

在实际 bd 部署目录执行下列检查，`job_jar` 使用当前生效 `app_resource` 指向的文件。

```bash
job_jar='jobs/compare-spark-1.0.0-SNAPSHOT.jar'
jar tf "$job_jar" | grep 'QueryFieldResolver.class'
javap -classpath "$job_jar" -p cn.sunline.tss.tssveri.spark.SparkHandlerTable \
  | grep 'lambda.*RddToPair'
```

本次 JDK 17 构建的行映射方法为 `lambda$RddToPair$64ed6cd6$1`，历史位置读取实现包含 `lambda$RddToPair$4f96395$1`。结合本次任务的提交日志与 Driver 作业类来源，可进一步定位实际提交文件或 Spark 类路径中的旧同名类。

本版管理台导入兼容 Axon 自定义 SQL 中的反斜杠。`orig_sql`、`dest_sql` 的 `CONVERT(0x... USING utf8mb4)` 由服务解码后通过 JDBC 参数保存，普通字符串查询也按标准 SQL 单引号规则解析后参数化保存。该修复升级 bd 服务即可生效，原下载脚本可直接重新导入，本次兼容修复无需数据库迁移。

## 单表 HASH 分区上限升级

本版在 bd 单表配置编辑页增加“最大 HASH 分区数”，默认 64，允许 1～256 整数。Spark 仍按两侧 SQL 实际行数自动选择分区数，最终不超过本表上限。例如 2 亿行、上限 100 时实际使用 100 分区；小表不会因上限提高而被强制放大分区数。

已有元数据库按以下顺序升级：

1. 停止 bd，等待全部在途 Spark 作业结束。
2. 连接服务与 Spark 使用的同一元数据库；GaussDB/PostgreSQL 设置正确 `search_path`，GDB/MySQL 选择正确数据库。确认 `TSS_BCOMP_CONF_NEW` 尚无 `BCOMP_MAX_PARTITION_NUM`。
3. GaussDB/PostgreSQL 执行一次 `sql/add_bcomp_max_partition_num_new.sql`；GDB/MySQL 执行一次 `sql/add_bcomp_max_partition_num_gdb.sql`。脚本增加默认 64、范围 1～256 的整数列，保留原配置和结果。部分执行后先检查实际结构；GDB/MySQL DDL 会隐式提交。
4. 同时部署本次 service、Spark 作业 JAR 和内嵌前端，确认 `app_resource` 指向本次作业 JAR，再启动服务。
5. 用小表保存上限 128 后重开页面确认，发起任务并检查实际 `BCOMP_READ_MODE`。上限 128 并不表示小表必须使用 128 分区。

全新空库执行最新完整建表脚本，无需重复执行增量。应用不会自动执行 DDL；漏迁移时保存或运行明确失败。源码包和发布包均包含上述两个增量。旧 Axon 8/10/11/13 列脚本不变；通过管理台重复导入会保留相同类型 2 配置编号的上限，新编号默认 64，复制配置继承上限。

旧 Axon 配置可能未填写日期模式，页面显示“未指定”。保存兼容修复允许保留此空值并调整最大 HASH 分区数，不强制改成“同日”，原任务核对日期推导保持不变。已完成上限升级的环境，本次日期模式校验修复只需重新构建并更新 bd 服务 JAR，无新增 SQL；无需重跑已执行的上限增量。非空日期模式仍只允许 `1` 或 `2`。

## 核对配置名称查询升级

本版在“核对配置”列表增加配置名称关键词查询，支持忽略大小写的字面子串匹配；服务端对全部匹配项分页，非仅当前页筛选。关键词最多100字符，`_`、`%`、`!` 按名称原字符处理。查询/回车和重置会回第一页，地址栏保留关键词与页码；已有跨页选择仍保留。

本次需要更新 bd 服务 JAR 及其内嵌前端，无新增 DDL，保留现场已部署的 Spark 作业 JAR。源码 ZIP 已包含本次构建后的前端，内网无需安装 Node/npm；JDK17和原有 Maven 镜像依赖仍需齐全。Spark3.4现场可在解压后的源码根目录单独构建服务：

```bash
mvn -pl compare-service -Pspark-3.4 -Dskip.installnodenpm=true -Dskip.npm=true clean package
```

使用内网默认 BES profile，不使用仅供本地验证的 `local-servlet-tests`。等待在途作业结束后停止 bd，备份并替换 `lib/compare-service-1.0.0-SNAPSHOT.jar`，保留现场密码/连接/驱动配置和 Spark JAR。重新启动后刷新浏览器，在配置列表输入名称片段并查询；“重置”应恢复全部列表。独立部署前端的环境同时部署本次 `compare-ui/dist` 静态资源。

## Spark 长任务元库连接修复

本次改造让 Driver 配置读取、读取策略回写、结果发布各使用独立短连接，COUNT 与两遍计算之间不保留旧的 Driver 元数据库连接。发布连接在计算结束后才创建，原发布事务只执行一次；事务开始后或提交结果不明时不会自动重连重放。此改造移除旧连接长时间闲置后被复用的风险，不能替代现场数据库/网络断链原因确认。

已完成前述版本升级的环境，本次只需更新 Spark 作业 JAR，无新增 DDL，无需重跑已执行的分区上限增量。服务、前端、密码配置及 JDBC 驱动版本沿用现场设置。Spark 3.4.0 可在源码根目录用 JDK17 单独构建作业：

```bash
mvn -pl compare-spark -Pspark-3.4 clean package
```

构建仍需内网 Maven 镜像提供原有依赖。停止领取新任务并等待全部在途 Spark 作业结束，备份当前实际 `app_resource` 指向的 JAR，再替换为本次 `compare-spark/target/compare-spark-1.0.0-SNAPSHOT.jar`；保持现有驱动路径，恢复服务后按失败业务日期重新发起核对。对齐提交日志中的 JAR SHA-256 和 Driver 类来源，确认实际使用新版。仅修改服务 Hikari 连接池或提高分区数不能改变旧 Spark Driver 的连接生命周期。

失败日志现在提供固定 `phase` 和合法 `SQLSTATE`。`PUBLISH` 阶段的 08 类 SQLState 应结合数据库日志、主备切换和网络设备记录定位；原始 SQL、密码和业务值继续不输出。`FINISHED` 只代表 Spark 应用状态，任务详情仍以元库中的原子发布状态为准。

## Spark 本地磁盘配置

新版服务会将应用配置中的非空 `spark.local.dir` 传入 Spark 提交命令，支持含空格路径及逗号分隔的多个目录。缺失或空白时由 Spark 自身配置选择目录。可在部署的 `config/application-local.properties` 中设置以下属性，将示例路径替换为实际的大磁盘目录。

```properties
spark.local.dir=/data/spark-local
spark.rdd.compress=true
```

正常服务提交默认启用 `spark.rdd.compress=true`，压缩 `MEMORY_AND_DISK_SER` 的序列化 RDD 缓存及其落盘内容，可显式设置 `false`。压缩会消耗 CPU，磁盘收益取决于实际数据。两阶段统计缓存完整 cogroup 数据，包含全部配置字段和一致记录，样本上限控制最终保存的差异样本数量。

Standalone 部署还需在每个 Worker 实际使用的 `${SPARK_CONF_DIR:-$SPARK_HOME/conf}/spark-env.sh` 中设置本地根目录。

```bash
export SPARK_LOCAL_DIRS=/data/spark-local
```

各节点目录需存在于预期挂载点，且 Spark 运行账户可写。等待在途作业结束后重启相应 Worker，再发起新任务。Spark 3.4 的 Standalone Worker 会为 Executor 设置 `SPARK_EXECUTOR_DIRS`，该值优先于应用的 `spark.local.dir`。因此需要逐个 Worker 核对运行环境与最终缓存目录。

每个 Executor 每个应用首次读取时会输出“Spark 本地存储”日志，包含实际 `DiskBlockManager` 目录、executorId、可用字节数、总字节数及缓存压缩开关。Spark 自身的 `Created local directory at .../blockmgr-...` 日志也可以核对实际路径。在报错 Executor 所在节点执行下面的只读检查，替换为日志中的实际目录。

```bash
spark_dir='/data/spark-local'
df -hT "$spark_dir"
df -i "$spark_dir"
findmnt -T "$spark_dir"
```

核对可用容量、inode 及挂载点，结合任务执行时的峰值占用判断容量。磁盘总容量 600 GB 仍需结合该节点实际剩余空间、缓存行宽、压缩率和并发任务评估。

## Spark 失败与退出原因

服务提交日志会记录任务编号、任务日期、批次、时点、application ID 及实际超时秒数。`compare.spark-timeout-seconds=0` 表示等待 Spark 终态，正数表示本次提交的等待上限。超时配置在创建子进程前解析。

主动终止前，服务日志记录固定原因 `BATCH_CANCELLED`、`WAIT_TIMEOUT` 或 `WAIT_INTERRUPTED`，并关联 application ID 或批次。服务停止时会先记录等待运行中任务的宽限秒数，超出宽限后记录中断等待线程的事件。部署重启及停止批次都应结合这些日志核对。

任务失败详情保留已识别的磁盘空间耗尽、内存不足及数组下标越界等固定诊断，字段名称解析失败继续显示对应字段提示。未知失败显示有界异常类型链，异常消息中的 SQL、业务值和连接参数沿保密规则处理。Spark 正文执行失败时先保存主异常原因，再关闭 SparkContext。关闭异常作为附加异常保留在最终安全日志及重抛异常中。

Executor 的 `Driver commanded a shutdown`、`disconnected during shutdown` 和 `RECEIVED SIGNAL TERM` 记录退出阶段。定位时，先按 application ID 对齐服务端的主动终止原因，再查看 Driver 的首个异常和任务失败详情。Spark Launcher 通知 `FINISHED` 后，服务还会检查任务表的发布结果是否完整。

### 字段配置广播的只读集合兼容修复

若首次失败为 `SparkException -> IOException -> UnsupportedOperationException`，Executor 堆栈包含 `ImmutableCollections$AbstractImmutableCollection.add`、`CollectionSerializer.read` 和 `TorrentBroadcast`，则是字段配置的 Java 只读列表无法被 Kryo 恢复。字段解析返回的不可变列表在广播边界复制成 `ArrayList` 后再传给 Executor；字段名、映射位置和核对规则保留原值。先前 `local[2]` 测试可能直接使用 Driver 缓存，没有读取广播字节；回归测试会驱逐原对象缓存后读取真实广播分片。

该修复只需重新构建并替换 `app_resource` 实际指向的 Spark 作业 JAR，无数据库迁移或新增配置项。暂停发起任务，等待全部在途 Spark 作业结束后停止 BD，备份实际作业 JAR，再替换为与集群版本匹配的构建产物。Spark 3.4.x 使用 `-Pspark-3.4` 构建，Spark 3.5.x 使用默认构建。启动 BD 后先重发一张先前失败的小表，确认完成并生成结果，再恢复批量比对。核对服务提交日志中的 `resource`、`sha256` 和 Driver 的作业类来源，确保提交了新文件。保留现有数据库、驱动和连接配置。

## 构建与验收

现场 Spark 为 3.4.0 时，在源码根目录使用以下入口，`spark-3.4` 同时选择匹配的 Spark 3.4.0 和作业模块 Jackson 2.14.2。

```bash
bin/package.sh -Pspark-3.4 -Dskip.installnodenpm=true -Dskip.npm=true clean
```

默认构建选择 Spark 3.5.3 和作业模块 Jackson 2.15.2。服务的 Spring Boot Jackson 依赖使用独立依赖管理。完成构建后，部署发布包里的 `lib/compare-service-1.0.0-SNAPSHOT.jar` 和 `jobs/compare-spark-1.0.0-SNAPSHOT.jar`，并核对 `app_resource` 的最终路径。

唯一索引空键支持通过新版 Spark 作业生效。含 SQL NULL 的同一规范化业务键在两侧各实际出现一条时，按同位置 NULL 相等配对，继续使用正常字段规则；逐字段比较跳过两侧原值均为 NULL 的字段，金额表示、日期、枚举、忽略字段和值沿用原有比较规则。若任一侧实际重复，继续按 SQL 返回的原始配置字段内容和次数处理；仅空串/空白键保持既有策略。NULL 不作为任意值的通配符，键中保留 NULL 字段位置和原始回查值。

本次 NULL 唯一配对改造只需替换实际 `app_resource` 指向的 Spark 作业 JAR，保留现有元数据库、服务和前端配置。先结束在途作业、停止 BD 并备份实际 JAR，再部署与集群版本匹配的产物，启动后重跑对应业务日期。旧结果仍是旧算法的执行快照，刷新页面不会自动重分类。先用两侧各一条且主键含 NULL 的小配置验收字段差异、字段计数及样本，再核对实际重复键的次数统计；抽样和全量样本共用此配对逻辑，无新增DDL。

升级已有元数据库时，先在 bd 服务与 Spark 使用的 schema 执行 `sql/add_bcomp_result_module_new.sql`，再替换服务和 Spark JAR。新建环境直接使用包含领域列的 `sql/create_bcomp_new.sql`。历史结果的领域为空；新导入 Axon 配置并成功运行后，每日结果才会保存领域快照。

Axon 新版 `_new` 导出为 13 列配置，在原 11 列后追加 nullable 的 `reviser_name,reviser_username`（各最长 100 字符）；导入同时兼容 8、10、11 列旧脚本。已有元数据库升级时，先停止 bd 并确认全部在途 Spark 作业结束，在服务与 Spark 使用的同一库执行修订人增量。GaussDB 先设置正确 `search_path`，执行 `sql/add_bcomp_reviser_new.sql`；GDB/MySQL 先选择正确数据库，执行 `sql/add_bcomp_reviser_gdb.sql`。确认两个 `VARCHAR(100)` 可空列已存在后，再启动新版服务并导入脚本。增量保留原配置，旧行修订人字段为 NULL；只执行一次，部分执行后先检查列是否存在。GDB/MySQL DDL 会隐式提交，事务不能保证升级回滚。全新空库分别使用最新 `sql/create_bcomp_new.sql`、`sql/create_bcomp_gdb.sql`，无需重复执行此增量。

### 恢复导出报表时升级结果结构

先停止 bd 并等待在途 Spark 作业全部结束，再检查服务与 Spark 实际使用的元数据库 schema。已有库按当前结构补齐以下迁移。

| 元数据库 | 完整字段统计 | 结果负责人快照 |
|---|---|---|
| GaussDB / PostgreSQL 兼容 | `sql/add_bcomp_field_counts_new.sql` | `sql/add_bcomp_result_reviser_new.sql` |
| GDB / MySQL | `sql/add_bcomp_field_counts_gdb.sql` | `sql/add_bcomp_result_reviser_gdb.sql` |

字段统计迁移新增 `TSS_BCOMP_FIELD_COUNT_NEW` 和结果表的 `FIELD_COUNTS_VERSION`、`FIELD_COUNTS_SIZE`。结果负责人迁移为 `TSS_BCOMP_RESULT_NEW` 增加可空的 `REVISER_NAME`、`REVISER_USERNAME`，可单独用于已经完成配置表修订人升级的环境。

GaussDB 设置正确 `search_path` 后可以用下列查询检查现有列。GDB/MySQL 将 `current_schema()` 换成 `database()`。

```sql
SELECT table_name, column_name, data_type
FROM information_schema.columns
WHERE table_schema = current_schema()
  AND lower(table_name) IN ('tss_bcomp_result_new', 'tss_bcomp_field_count_new')
ORDER BY table_name, ordinal_position;
```

每日结果表、字段组合表及领域快照应已存在，字段组合表需有 `COLLAPSED_PATTERN_COUNT`。缺失时先按字段统计脚本注释补对应数据库的前置迁移。各增量按实际结构执行一次，部分执行过的脚本应检查后只执行缺失语句。GDB/MySQL 的 DDL 会隐式提交。全新空库直接使用最新 `create_bcomp_new.sql` 或 `create_bcomp_gdb.sql` 建齐二十七张表。

升级全量差异模式时，停服并等待在途 Spark 任务结束，根据元库选择 `sql/add_bcomp_full_details_new.sql`（GaussDB）或 `sql/add_bcomp_full_details_gdb.sql`（GDB/MySQL）。确认运行标识、暂存、获胜分区三张表均已创建，差异明细序号及已存数量列已扩为 BIGINT，再同时部署服务、Spark JAR 和内嵌前端。全量比对和清理需要暂存及结果表的读写权限和事务日志空间。

结构升级完成后，同步替换 service、Spark JAR 和内嵌前端，再启动服务。页面右上角显示“导出报表”，按已查询日期导出全部成功结果，包含领域汇总、表明细和表字段明细。普通抽样结果的精确字段统计独立保存，样本过期后仍可导出；新版全量专表结果须在七个自然日保留期内读取实际差异及规则版本，过期后不回退冻结计数冒充当前结果。历史结果缺少精确统计时会提示 `FIELD_COUNTS_UNAVAILABLE`，需用新版 Spark 重跑对应业务日期。该日期无成功结果时会提示没有可导出的结果。

### 执行构建

以下以默认包名为例；使用交付的实际ZIP文件名及同目录校验文件，在独立目录操作。SHA-256和ZIP完整性校验通过，并确认 `SOURCE-COMMIT.txt` 与本次交付提交一致后，才继续安装和构建。若 `settings.xml` 配置了自定义 `<localRepository>`，将安装命令改为 `bash offline-maven/install.sh /实际本地仓库路径`。现场Spark3.4使用下列profile；其他版本按现场选择。

```bash
sha256sum -c tss-compare-source-1.0.0-SNAPSHOT.zip.sha256
unzip -t tss-compare-source-1.0.0-SNAPSHOT.zip
unzip tss-compare-source-1.0.0-SNAPSHOT.zip
cd tss-compare-source-1.0.0-SNAPSHOT
cat SOURCE-COMMIT.txt
export JAVA_HOME=/path/to/jdk17
bash offline-maven/install.sh
bash bin/package.sh -Pspark-3.4 -Dskip.installnodenpm=true -Dskip.npm=true clean
```

构建成功后检查：

```bash
jar tf compare-service/target/compare-service-1.0.0-SNAPSHOT.jar \
  | grep '^BOOT-INF/classes/static/index.html$'
jar tf compare-service/target/compare-service-1.0.0-SNAPSHOT.jar \
  | grep 'BOOT-INF/lib/bes-lite-spring-boot-starter-3.x-11.5.0.004.jar'
jar tf compare-service/target/compare-service-1.0.0-SNAPSHOT.jar \
  | grep '^BOOT-INF/lib/poi-ooxml-5.3.0.jar$'
if jar tf compare-service/target/compare-service-1.0.0-SNAPSHOT.jar | grep -E 'BOOT-INF/lib/(spring-boot-starter-tomcat|tomcat-embed)'; then
  echo 'BES 发布 JAR 中不应包含内嵌 Tomcat' >&2
  exit 1
fi

tar -tzf target/tss-compare-1.0.0-SNAPSHOT.tar.gz
tar -tzf target/tss-compare-1.0.0-SNAPSHOT.tar.gz \
  | grep -E 'sql/add_bcomp_(field_counts|result_reviser|max_partition_num)_(new|gdb)\.sql$'
```

验收输出应包含管理台首页、BES Starter、POI 5.3.0、四个导出升级脚本和两个 HASH 分区上限增量脚本。发布包还应包含 Spark 作业 JAR、运行时 JDBC 驱动、配置示例和启动脚本。上述跳过参数会继续运行后端和 Spark 测试。外网 `-Plocal-servlet-tests` 用于本地测试，内网 BES 发布使用默认 profile。

部署时在 `config/bd.env` 中填写 `TSS_METADATA_PASSWORD='ENC(...)'`。使用 `bin/encrypt-password.sh` 从终端读取元库明文密码并生成密文；加密与运行时都需由外部环境注入同一个 `JASYPT_ENCRYPTOR_PASSWORD`，不要把口令写入源码包或 `bd.env`。启动后检查 BES 的 WebServer 日志和管理台/API 实际可访问；仅通过 Maven 构建不能证明厂商容器运行兼容。

真实 GaussDB、Spark Master、厂商驱动和生产配置不属于源码构建条件，必须在部署验收阶段单独提供和验证。

### 同表多配置固定身份升级（NEW17）

在本项目现行全量明细结构基础上，先排空任务并停止服务，再按元库类型执行一次 `sql/add_bcomp_configuration_identity_new.sql` 或 `sql/add_bcomp_configuration_identity_gdb.sql`。增量为配置和结果增加三个展示元信息，并创建永久映射表 `TSS_BCOMP_CONFIG_ID_NEW` 与编号分配器 `TSS_BCOMP_CONFIG_ALLOC_NEW`；配置旧行回填自身代码，历史结果的新元信息保持NULL。新建空库使用最新 `create_bcomp_*` 一次建齐二十七张表，分配器包含初始化游标；已有库不要重复运行全量DDL。

服务和Spark必须一同更新，预编译前端随服务一起交付。**NEW17脚本必须通过管理台配置导入或 `/api/configurations/import` 上传，不能直接向元数据库执行替换脚本。** 文件中的编号仅作包内关联，服务会按固定 `BCOMP_NAME` 永久映射三张配置表的内部编号。旧NEW格式仍可上传，删除配置不回收内部编号，历史结果不会因包内顺序变化而改派。

这两张永久身份表不能加入运行数据清理。首次导入会保留当前及历史占号；若同一编号/代码的旧历史存在歧义，返回 `CONFIGURATION_IDENTITY_AMBIGUOUS` 并回滚整批。应先核对旧数据的实际身份关系，再按明确映射修复；不能通过清空注册表消除错误。GDB/MySQL DDL隐式提交，部分执行后需检查实际结构再补缺失语句。

结果的旧 `CONFIGURATION_NAME`/`configurationName` 和Excel“表”列继续是固定代码。人类名称使用新增 `CONFIGURATION_DISPLAY_NAME`/`configurationDisplayName`，Excel“真实表名、配置名称、查询条件”追加在两个明细Sheet旧列之后；历史空元信息保留空白，不按当前SQL猜测。

## 全量存档与规则过滤升级

尚未创建全量存档/规则基础表的环境，先执行对应 `add_bcomp_full_archive_filters_*` 增量，再同时替换服务、Spark和前端。已有这些基础表的环境不要重复执行，按实际列结构判断是否只需下述专表单列增量；完整执行顺序、七天保留语义及规则例子见 [全量存档与规则过滤升级](full-archive-rules.md)。无新增必填配置。

已部署配置专表版后，本次普通样本与全量统一七自然日只需替换服务 JAR 及其中内嵌前端，现有 Spark 作业 JAR 沿用，无新增 DDL、依赖或必填配置。保留现场配置即可；旧 `BD_DIFF_RETENTION_DAYS` / `compare.result.retention-days` 不再生效，无需删除。具体截止边界、定时与导入的清理范围、到期读取和验收步骤见[统一七自然日保留升级](seven-natural-day-retention.md)。

按配置自动创建专表的新版增量仅在已有全量归档头缺少RECORD_STORAGE_VERSION时执行 `add_bcomp_full_record_storage_*`。其余动态表由程序自动创建，不需逐表DDL，账号须具备相应建表权限；见[升级说明](full-archive-rules.md)。

## 全量专表实时统计升级

已具备上述专表结构的环境，本次无新增DDL、无新增必填配置，Spark及共享表结构不变。更新服务及其内嵌前端即可使用当前规则实时统计；若现场仍是更早版本，先完成前述基础迁移并同步升级服务、Spark和前端。源码包已嵌入本次编译的前端，内网无需Node/npm。

每个全量核对配置使用自己的 `TSS_BCOMP_FD_<配置编号>`，同一业务表的多个配置不会共用差异表。每日结果、全量存档的当前差异及导出按当前启用且绑定的规则从专表计算；规则变更后下一次读取自动生效，保留未忽略原始及历史手动版本。两侧输入量、原匹配量和任务/批次结果标为核对时执行快照。仅显式全量配置可绑定忽略SQL，退出全量前须解除全部规则绑定；Axon显式降级也会检查。保留最近七个自然日多次运行的政策不变。升级后用一个小配置验证规则保存、刷新、字段差异、分页与导出的统计一致；完整操作见[全量存档与规则过滤升级](full-archive-rules.md)。

## 自定义 JOIN 与“比对键重复”升级

1. 暂停派发核对任务，等待在途 Spark 作业结束。备份 BD 元库，停止 BD 服务。
2. 在服务和 Spark 实际连接的 **BD 元库** 执行一次对应的增量脚本。GaussDB/PostgreSQL 使用 `sql/add_bcomp_duplicate_keys_new.sql`，GDB/MySQL 使用 `sql/add_bcomp_duplicate_keys_gdb.sql`。脚本给每日结果、全量归档及过滤结果增加共八列，并更新左右两侧的行数守恒约束。已有行的新增计数初始化为 0。空库直接执行对应的最新 `create_bcomp_*.sql`。GDB 的 DDL 逐表提交，中断后先核对三张表的结构。
3. 按本页构建步骤更新 BD 服务（含新版管理台）和集群版本对应的 Spark 作业包。需要从 Axon 登记 JOIN 时，同时更新 Axon 的服务端和前端。配置仍需选中主表的一套完整主键或唯一索引。
4. 用含完整非空键的联表配置重新核对。若某个键原侧有 2 行、目标侧有 3 行，每日结果和导出报表的“比对键重复”均应增加 5。点开分类可以按完整键查看两侧行数及各字段样本值。样本限额作用于本类别保存的两侧物理行合计；限额 0 保留精确统计，全量保存模式将所有成员写入配置专表。含 NULL 的键继续按原规则处理。
5. 每日及全量归档的 Excel 默认包含重复行统计。需要具体键和值时，在导出按钮旁勾选“附带重复键样本”。每个已保存成员的每个展示字段占一个明细行，全量配置导出明细的文件大小和耗时会相应增加。
6. 历史结果保留原运行统计。需要查看某个业务日期的新分类时，重新运行该配置对应日期。

## 全量样本每批提交条数

在 BD 部署目录的 `config/bd.env` 中设置 `BD_FULL_SAMPLE_BATCH_SIZE`，由这台 BD 发起的所有全量样本任务统一使用。默认每个写分区累计 100 条差异后提交一次，可配置为 1 至 10000 的整数。下面的设置让每个分区每 500 条提交一次。

```bash
BD_FULL_SAMPLE_BATCH_SIZE=500
```

同时更新 BD 服务和与集群版本匹配的 Spark 作业 JAR，重启 BD 后新发起的任务会使用这个值。全量任务会提交分区末尾剩余的记录。普通抽样和只存汇总继续按原策略运行，本次升级无需执行数据库迁移。

按本次 `runId` 查看 Driver 日志中的 `phase=STAGE_FULL state=START`，其中 `batchSize` 是实际每批提交条数，`writerPartitions` 是本次写分区数。批量越大，每个写分区为待提交的差异行占用的内存也可能越多。

如果全量任务在 `READ_FULL_SAMPLE_BATCH_SIZE` 阶段提示 `spark.compare.fullSampleBatchSize` 取值无效，请检查 `bd.env` 里的 `BD_FULL_SAMPLE_BATCH_SIZE`。

## 全量存档的规则过滤并发

BD 读取已保存的全量差异，在应用服务内执行规则。部署新版 BD 后即可处理已有存档。可以在部署目录的 `config/bd.env` 调整以下两个正整数，重启 BD 生效。

```bash
BD_FILTER_ROW_THREADS=2
BD_FILTER_MAX_CONCURRENT_RUNS=2
```

- `BD_FILTER_ROW_THREADS` 默认 2，是每个归档同时计算差异行的最大线程数。设为 1 时串行计算。每次读取最多 128 行，规则判断完后由该归档的事务线程统一批量写库。整版成功后，页面和报表才可读取。
- `BD_FILTER_MAX_CONCURRENT_RUNS` 默认 2，是一个 BD 服务实例可同时构建版本的归档数。自动计算、手动应用和批量应用共用这个上限。同一运行的构建依次执行，已完成的当前规则版本可直接读取。

例如同时给 5 个归档应用规则，默认最多有 2 个归档在计算，每个归档最多使用 2 个行计算线程。每个归档只占用一个构建事务的数据库连接。每日结果页面可同时请求两份统计；单次导出每日报表依次准备各归档，每个归档内部使用上述行计算设置。

在 BD 部署目录执行 `grep 'phase=FILTER_SCAN' logs/bd-console.log | tail -20`，按 `runId` 和 `filterId` 查同一次构建。`readMs`、`computeMs`、`writeMs` 分别表示累计读取专表、计算规则及归并结果、写入派生明细和组合统计的毫秒数。单次运行的计算线程数主要影响 `computeMs`。

## 排查全量样本比对

同时更新 BD 服务和与集群版本对应的 Spark 作业 JAR 后，新运行的全量样本任务会输出以下日志。本次日志改动无需执行数据库脚本或修改配置。阶段和进度使用 INFO 级别。

**先找到本次运行。** 任务详情的失败原因中如果已有 `fullSample runId=...`，直接使用该值。若只有配置编号，在 BD 部署目录执行下列命令，按日期、批次找到本次任务。下面以配置 214 为例。

```bash
idx=214
grep -hF "bcompIndex=$idx " logs/bd-console*.log | grep -F 'fullSample runId=' | tail -10
```

如果已有 `runId`，可直接跳至下面的运行日志命令。若只看到作业状态，用以下命令找到 `application=` 后的 Spark 应用 ID。默认 client 模式的 Driver 在提交作业的 BD 主机上。示例配置使用 `spark.log.flag=true` 转发 spark-submit 输出。单独收集该进程日志的现场，将 `driver_log` 换成对应文件。Standalone 的 cluster 模式到运行该 Driver 的 Worker 页面，在对应的 `driver-*` 下查看 stderr 或 stdout。

```bash
grep -hF "taskIndex=$idx," logs/bd-console*.log | grep -F 'Spark application=' | tail -20
app_id='替换为本次应用ID'
driver_log=logs/bd-console.log
grep -F "applicationId=$app_id " "$driver_log" | grep -F 'phase=READ_METADATA state=START'
```

上一步会显示 `runId`、配置编号、批次和目标差异表名。用本次 `runId` 查看最近阶段，即使相同配置已重跑，也能区分每次尝试。若在读出全量配置前就已失败，请直接按应用 ID 查看 Driver 的“库表核对失败”记录。

```bash
run_id='替换为本次runId'
grep -hF "fullSample runId=$run_id " logs/bd-console*.log | tail -80
# Driver 日志另存时，查看对应的文件
# grep -F "fullSample runId=$run_id " "$driver_log" | tail -80
```

| 出现的阶段 | 如何判断 |
|---|---|
| `PREPARE_FULL_STORAGE`、`COUNT_SIDE` | 前者准备配置专表。结构校验失败时，`storageCheck=COLUMN_SET` 表示列集合不符，`PRIMARY_KEY` 表示主键不符。后者按 `side` 区分原侧和目标侧，成功时的 `rows` 是该侧输入行数，`elapsedMs` 是该侧计数耗时。 |
| `REGISTER_STAGE` | Driver 在 BD 元库登记本次暂存任务。成功后才提交分区写入作业。尚无 Executor 分区日志时，可先查看登记状态及 Spark Stages 中上游读取或 Shuffle 的进度。 |
| `STAGE_FULL`、`STAGE_PARTITION` | Driver 给出读取和写入分区数。进入此阶段后若迟迟未结束，到 Spark 应用的 Executors 页面打开相应 Executor 的 stderr 或 stdout，在 Worker 上按下方命令查看分区、尝试编号和最近操作。 |
| `STAGE_WINNER`、`VERIFY_STAGE_COUNTS` | 每个获选分区的 `stagedRows` 表示该分区暂存的差异行数。计数不符的日志带有分类顺序、预期值 `expected` 和实际值 `stored`。 |
| `LOCK_DAILY_RESULT`、`COPY_TO_ARCHIVE`、`COMMIT_PUBLICATION` | 分别对应锁定每日结果、写入配置差异专表和提交发布事务。出现 `state=FAILED` 时查看具体子阶段的 `diagnostic`，其中可包含 SQLSTATE。`COMMIT_PUBLICATION state=DONE` 表示元库已确认提交。`CLEANUP_STAGE state=DEFERRED` 表示暂存清理延后。`COMPLETE state=DONE` 表示本次核对作业完成。 |

```bash
# 在对应 Worker 上将路径换成该应用、该 Executor 的实际日志
executor_log='替换为Executor日志路径'
grep -F "fullSample runId=$run_id phase=STAGE_PARTITION " "$executor_log" | tail -30
```

`groupsCompared` 是本次分区尝试已比完的分组数，`matchedRows` 是已匹配的行对数，`committedRows` 是已提交到暂存表的差异行数。比对推进或批次提交时才会产生进度，数据库调用阻塞期间可结合最后的 `operation` 和 Worker 日志定位。Spark 重试会更换 `attempt`，汇总时只使用 Driver 的 `STAGE_WINNER`。

如果比对已经完成，打开报表或应用忽略规则时才变慢，在 BD 主机按同一运行标识查看规则扫描。首次计算时会记录 `filterId`、扫描行数 `processedRows` 和完成时的排除行数 `excludedRows`。复用已有结果时可跳过扫描。

```bash
grep -F "fullSample runId=$run_id phase=FILTER_SCAN " logs/bd-console.log | tail -20
```
