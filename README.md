# TSS Spark 数据库比对微服务

从 `/Users/wangshanhe/Downloads/tss-verisvr 2` 拆出的独立工程。运行时不依赖旧 tss-verisvr 服务、文件服务器或 Redis。

- `compare-service`：Spring Boot 服务，轮询 TSS_BCOMP_TASK_NEW，只领取 `BCOMP_TYPE='2'` 库表任务，提交并等待 Spark。
- `compare-spark`：独立普通 JAR，保留原 `cn.sunline.tss.tssveri.spark.SparkHandlerTable` 和比对主体。
- `compare-ui`：按独立服务 API 新开发的 React 管理台，随 `compare-service` JAR 同包发布。原工程没有页面源码，因此没有从其他工程拼接页面。

## 不变的兼容边界

通过 `sql/create_bcomp_new.sql` 新建二十七张基础表，全量配置专属差异表由程序自动创建（业务表为空，编号分配器含一行初始状态），包含九张核对业务表、两张批次表、一张每日汇总表、一张差异字段组合汇总表、一张完整字段统计表、三张全量明细暂存相关表、两张永久配置身份/编号分配表，以及八张全量存档/过滤表。枚举、忽略值和差异字段依赖同样使用独占新表。

| 运行时表 | 用途 |
|---|---|
| `TSS_BCOMP_RESULT_NEW` | 每日全量汇总与最新成功结果版本 |
| `TSS_BCOMP_FIELD_DIFF_NEW` | 差异字段组合及折叠统计 |
| `TSS_BCOMP_FIELD_COUNT_NEW` | 报表使用的完整字段差异行计数 |
| TSS_BCOMP_CONF_NEW | 核对类型、名称、分片等配置 |
| TSS_BCOMP_DATABASE_CONFIG_NEW | 两侧连接信息及原AES密文/密钥 |
| TSS_BCOMP_TABLE_SQL_NEW | 两侧SQL和数据库ID |
| TSS_BCOMP_FIELD_NEW | 字段位置、类型、业务键、分区列、忽略规则 |
| TSS_BCOMP_ENUM_NEW / TSS_IGNORE_VALUE_NEW | 枚举映射与忽略值 |
| TSS_BCOMP_BATCH_NEW / TSS_BCOMP_BATCH_ITEM_NEW | 批次请求身份、任务清单与名称快照 |
| TSS_BCOMP_TASK_NEW | 原任务状态与统计 |
| TSS_BCOMP_DTL_NEW | 已发布的差异明细 |
| TSS_BCOMP_FULL_RUN_NEW / TSS_BCOMP_FULL_STAGE_NEW / TSS_BCOMP_FULL_WIN_NEW | 全量任务运行标识、各尝试暂存行及获胜分区清单 |
| TSS_BCOMP_DIFFFIELD_NEW | 原作业保留的预编译查询依赖 |

类型代码、从1开始的字段位置、`${HDRQ}`替换、`|+|`内容分隔符、重复键`#MD5`、明细结果代码全部保留。服务发送原来的21个位置参数。可选字段 `BCOMP_SHARD_STRATEGY`、`BCOMP_READ_MODE` 缺失时沿用原回退行为。

Spark 固定使用主键 HASH 读取，全量计数及按表配置保存的差异明细由 Driver 事务发布；兼容 BIGINT/NUMERIC 字段位置。原文件 SHA-256 见 `docs/migration/source-provenance.json`。

## 构建与测试

要求 JDK 17、Maven 3.9+。构建会自动安装固定版本 Node 22.14.0/npm 10.9.2，执行前端测试与构建，再复制到 Boot JAR。与原 POM 一致，使用 Spark 3.5.3 / Scala 2.12 和 Spring Boot 3.3.10。不要沿用旧示例中指向 Spark 3.3.2 的 `spark_home`；集群发行版需要匹配 3.5.3。

```bash
mvn clean verify
bin/package.sh
bin/package-source.sh
```

需要送入内网重新构建时，先在本机完成验证，再使用 `bin/package-source.sh` 生成后端源码ZIP和SHA-256校验文件。预编译前端放入包内 `compare-service/src/main/resources/static/`，不含 `compare-ui` 工程。先验包、核对 `SOURCE-COMMIT.txt`，再运行 `bash offline-maven/install.sh` 安装精选JSQLParser和构建插件补充；其余原有依赖、BES及指定openGauss版本由企业镜像提供。内网跳过Node/npm即可构建服务和Spark，实际profile及命令见[内网源码构建说明](docs/migration/intranet-build.md)。ZIP不含完整Maven依赖缓存，完全离线且没有企业制品镜像时不能单独完成构建。

测试只使用隔离 H2 和前端模拟 API，不连接业务库：服务任务领取/并发、原21参数/AES、管理 API、刷新/失败回写、HTTP/SPA 启动，以及本地 Spark 相同/差异/缺行/重复键入库。H2测试表只在 `src/test` 中，不随服务发布。

产物：

```text
target/tss-compare-1.0.0-SNAPSHOT.tar.gz
  tss-compare/
    start.sh                  # 后台启动并记录bd.pid
    stop.sh                   # SIGTERM优雅停止
    lib/compare-service-1.0.0-SNAPSHOT.jar
    jobs/compare-spark-1.0.0-SNAPSHOT.jar
    drivers/                  # Oracle/PostgreSQL/MySQL/openGauss运行时驱动
    config/application-local.properties.example
    bin/start.sh
```

Spark Core/SQL 不进入服务依赖或作业包，由 Spark 集群提供。Spark 模块的 provided Jackson 使用 2.15.2，与 Spark 3.5.3 的 Scala Jackson 模块匹配，避免继承 Boot Jackson 版本造成运行冲突。

字段映射默认按配置 `FIELD_NAME` 与两侧 SQL 返回列名或 `AS` 别名匹配，不区分大小写。两侧 SQL 可使用不同列顺序，例如 `source_column AS FIELD_NAME`；配置字段英文名必须唯一，SQL 缺少对应列或返回重名列时任务失败。旧 `FIELD_OLD_INDEX`、`FIELD_NEW_INDEX` 继续保留，名称模式忽略其位置值。部署属性 `compare.field-match-by-name=${BD_FIELD_MATCH_BY_NAME:true}` 控制此行为；显式设置 `BD_FIELD_MATCH_BY_NAME=false` 可使用历史位置映射，位置必须为正整数且两侧各自唯一。升级时同时部署匹配版本的服务与 Spark 作业 JAR，并使用本次构建中集成的前端。

名称模式提交任务前，服务检查最终 `app_resource` 指向的真实 JAR，确认其中包含所选主类和 `QueryFieldResolver`。缺少必需类时，任务会直接显示实际作业路径及部署错误。提交日志记录作业真实路径、SHA-256、主类和字段匹配模式，并通过 SHA-256 与 application ID 关联。Spark Driver 启动时记录实际加载的作业类来源和匹配模式。配置文件中的 `app_resource` 应指向本次发布物的 `jobs/compare-spark-1.0.0-SNAPSHOT.jar`。

Spark 3.4.0 集群使用 `-Pspark-3.4` 构建，配套作业模块 Jackson 2.14.2。默认构建使用 Spark 3.5.3 和作业模块 Jackson 2.15.2。两种构建均保持服务独立的 Spring Boot Jackson 依赖管理。

核对键可以来自包含 NULL 的唯一索引。GaussDB 的 Oracle 兼容语义会把空字符串视为 NULL，因此 HASH 对每个数值结果单独执行 `COALESCE(...,0)`，确保任一索引字段为空时，该行仍落入一个读取分区；空键记录继续按实际出现次数参与全量统计。运行前的单行 HASH 探测若返回 NULL 或越界桶号，任务直接失败，避免把无效读取计划当作正常结果发布。

含 SQL NULL 的业务键先检查两侧实际出现次数：两侧各一条时按同位置 NULL 相等配对，继续执行正常字段核对，金额、日期、枚举和忽略规则均生效；两侧原值都为 NULL 的字段跳过比较。键的字段顺序与 NULL 占位保留，NULL 对非 NULL 不匹配。任一侧同键实际多条时继续按原始内容和次数抵消；仅空字符串/空白键的既有行为保持。此改造只需更新 Spark 作业 JAR 并重新核对生成结果，无数据库迁移；历史已发布分类不会自动改变。

`SparkJobLauncher` 显式传递应用配置中的非空 `spark.local.dir`，支持逗号分隔多个目录。Standalone Executor 的缓存目录由运行节点的 Worker 环境决定，各 Worker 应在实际使用的 `spark-env.sh` 设置 `SPARK_LOCAL_DIRS`，等待在途任务结束后重启 Worker，再发起新任务。默认提交 `spark.rdd.compress=true` 压缩序列化 RDD 缓存，可在应用配置中显式设为 `false`。每个 Executor 首次读取时记录实际 `blockmgr` 目录、可用/总字节数和压缩开关。两阶段比较会缓存完整分组数据，磁盘预算需结合全量行数、行宽及压缩率评估。部署检查见 [内网源码构建说明](docs/migration/intranet-build.md)。

## 管理台

“核对配置”列表支持按配置名称关键词查询，忽略大小写、匹配名称中包含的文字；`_`、`%` 和 `!` 按普通字符处理。输入后点击“查询”或按回车，“重置”恢复全部列表。查询在服务端覆盖所有配置，匹配结果继续分页，地址栏保留关键词和页码；切换关键词回到第一页。跨页勾选在搜索时保留，“选择当前页”只勾选可见项，“发起全部比对”仍保持原来的全部配置范围。

名称查询需要配套更新 bd 服务及其内嵌前端，无数据库结构迁移，现有 Spark 作业 JAR 沿用。

### 核对配置的 SQL 和业务键

在「核对配置 → 编辑」选择两个连接，输入两侧查询。支持表名、单条只读 SELECT 和 Axon 导出的带别名子查询。可直接点「保存配置」，也可点「解析 SQL」先查看结果。服务分别在源库、目标库检查执行计划及零行查询的结果列。保存时再次校验，校验失败不覆盖原配置。裸 SELECT 会自动加上 Spark 所需的括号和别名。日期占位符 `${HDRQ}` 保留到任务执行时再替换，校验使用当前日期。

- 真实表名留空时取源端主表。例如配置标识是 `acct_1`，查询使用 `FROM acct`，真实表名就是 `acct`。已登记的配置不能通过改写源 SQL 切换到另一张表。
- 两侧 SQL 必须归属同一张主表，最终返回的列名必须一一对应。解析和保存时会先取两侧外层 FROM 的首张物理表，按数据库的标识符规则核对表名。若引号或大小写使数据库实际识别为不同表，也会拒绝保存。两库的 schema、表别名、筛选条件和列顺序可不同。即使查询字段完全相同，`acct` 与 `acct_history` 也不能配对。JOIN 请使用外层 FROM 首表的列或首表别名加 `.*`，辅助表可用于 JOIN、EXISTS 筛选。
- 要按某笔业务的交易笔数筛选，可在外层 `EXISTS` 或 `NOT EXISTS` 的 WHERE 中写 `c.id IN (SELECT b.id FROM txn b JOIN calendar d ON b.txn_dt=d.biz_dt GROUP BY b.id HAVING COUNT(*)=1)`。这会选出关联后恰好一行的编号。日历表若有重复日期，笔数也会受影响。内层支持多张基础表，须只选一列、按同一列分组，并用 `COUNT(*)` 或 `COUNT(1)` 与整数比较。原 SQL 保留在脚本中，筛选列不会加入字段规则。
- 为保证 TSS 导出可回补，解析、保存和导出都会拒绝未分组的 IN 子查询、NOT IN 子查询，以及在上述 IN 中继续套 SELECT。普通常量列表如 `IN (1,2)` 不受影响。已有配置不会被批量改写，导出校验未通过时请根据清单修改后重试。
- 普通字段按结果列名匹配，忽略大小写。源端 `old_amt AS balance` 和目标端 `new_amt AS balance` 会生成一条 `balance` 规则。两端引用的列须在各自主表中存在，别名可自由指定为不重复的英文字段名。也可只在一侧改名来匹配另一侧的列名。计算列须指定别名。
- 字段规则按源端顺序生成，两侧列位置分别记录。已有同名字段保留类型、备注、枚举和忽略设置，已移出查询的字段将从规则中移除。新增字段按 Axon 的字符规则比对，可在保存前调整。枚举需已有映射。
- 业务键按两侧最终结果列名匹配源主表的一组完整主键或唯一索引，忽略大小写。以主键 `a` 为例，`MAX(a) AS a`、`COALESCE(a, 0) AS a` 和 `b AS a` 都能匹配 a。单独返回 `a AS a1` 时缺少 a。普通索引和缺列的联合索引不能当业务键。只有一组候选时自动勾选，多组时选择一组再保存。修改 SQL 或更换连接后需重新匹配。
- 聚合、计算或常量别名也能匹配键名，保存前请确认结果键在两侧稳定、唯一且非空。例如两侧 `MAX(period)` 不同，同一账户就可能无法配对。自定义物理回查仍需提供完整键列映射。
- 两个连接均需具备业务表查询、元数据读取和执行计划权限。Oracle 使用 EXPLAIN PLAN FOR 并回滚，需要可用的 PLAN_TABLE。使用计算列作为业务键并回补时，请同步更新 Axon 和 BD 的服务及配套前端。无需变更数据库结构或 Spark JAR。Axon 脚本批量导入和历史配置不自动重算，回补时仍由 Axon 按母库独立校验。两条 SQL 都要能在 BASE 母库解析，同名结果列的类型也要兼容。例如使用上述别名时，母库的 `acct` 表须同时包含 `old_amt` 和 `new_amt`。

服务根路径打开管理台，提供运行总览、任务创建与分页查询、任务详情和差异分页、核对配置创建/编辑/复制、数据库连接创建/编辑，以及 light/dark/system 主题。列表默认每页20条，最多100条；页面仅管理 `BCOMP_TYPE='2'`。

管理台使用 `TSS_BCOMP_*_NEW` 表；每日结果升级新增汇总表并扩展任务与明细列，升级前须执行增量 SQL。配置以基本信息、两侧 SQL、字段规则为一个事务保存；状态1或2任务引用配置或数据库连接时拒绝修改。数据库密码与生成密钥不会出现在 API 响应，编辑时留空密码表示保留原密文。GaussDB、openGauss、PostgreSQL 兼容的比对连接必须在 JDBC URL 中提供非空 `currentSchema`；新建、修改、连接测试和创建任务都会校验，两侧连接缺少该参数时返回 `CURRENT_SCHEMA_REQUIRED`。

主要 API：

| 路径 | 用途 |
|---|---|
| `GET /api/dashboard` | 服务与当日任务总览 |
| `GET/POST /api/tasks` | 分页查询、创建状态1任务 |
| `GET /api/tasks/{index}/{date}/{batch}/{timeNode}` | 精确任务详情 |
| `GET .../differences` | 差异明细分页和结果过滤 |
| `GET/POST/PUT /api/configurations...` | 配置聚合查询、创建、修改、复制 |
| `POST /api/configurations/analyze-sql` | 解析两侧字段和业务键候选，不写入配置 |
| `GET/POST/PUT /api/databases...` | 数据库连接查询、创建、修改 |
| `POST /api/databases/test` | 测试未保存连接，不落库 |
| `POST /api/databases/{id}/test` | 复用已保存密码或使用本次临时密码测试 |
| `GET /api/results` | 按业务日期分页查询每日成功结果，支持领域、表名及负责人筛选 |
| `GET /api/results/export?date=yyyyMMdd` | 下载该日期全部成功结果的 Excel 报表 |

页面静态路由只覆盖管理台已知路径；`/api` 与 `/tss` 不进入 SPA 兜底。配置保存成功而进程内缓存刷新失败时，API 返回 `saved=true, cacheRefreshed=false`，页面明确提示刷新警告。

## 部署

1. 解压发布包到独立目录，例如 `/opt/tss-compare`。
2. 将 `config/application-local.properties.example` 复制为 `config/application-local.properties`，设置元数据库连接和 Spark 地址。也可把旧 `application-datasource.properties`、`application-executor.properties`、`application-spark.properties` 放在 `config/` 中；原数据库 `primary=frw` 及 `spring.datasource.dynamic.datasource.frw.*` 无需改名。不要复制旧 `application.properties` 的文件/Redis/MyBatis profiles。
3. 修改**部署属性** `app_resource`，指向新 `jobs/compare-spark-1.0.0-SNAPSHOT.jar`；设置 `spark_home` 指向本机 Spark 3.5.3。`spark_mainClass` 支持原“文件类,库表类”配置或单个库表类。没有修改数据库中任何表配置。
4. 按数据库实际协议选择驱动：
   - PostgreSQL 兼容的 GaussDB A（本项目元库默认配置）：`jdbc:postgresql://host:port/database?currentSchema=业务schema` 与 `org.postgresql.Driver`，发布包已包含 PostgreSQL 驱动。元库使用此协议时，`bd.env` 不需要填写 `BD_JDBC_JAR`。
   - 华为原生协议：`jdbc:gaussdb://host:port/database?currentSchema=业务schema` 与现场厂商文档指定的驱动类；将有合法授权的原生驱动 JAR 放入 `drivers/`。
   - openGauss：按现场版本确认 JDBC URL，例如 `jdbc:opengauss://host:port/database?currentSchema=业务schema`，驱动类为 `org.opengauss.Driver`。工程默认依赖 `org.opengauss:opengauss-jdbc:6.0.0-htrunk8`，完整构建后会自动进入服务 JAR 和发布包的 `drivers/`，无需手工修改 POM 或复制该 JAR。
   PostgreSQL 驱动不能处理 `jdbc:gaussdb` 等其他协议。openGauss 依赖不等于华为原生 GaussDB 驱动；`jdbc:gaussdb` 仍需现场厂商 JAR。`6.0.0-htrunk8` 不在 Maven Central，内网 Maven 仓库必须已有该制品。
   `currentSchema` 参数名大小写不敏感，但解码后的值不能为空。已有不合规连接仍可查看，服务不会推断或自动改写 schema；再次保存、测试或用于新任务前必须人工补齐。该规则只约束 `TSS_BCOMP_DATABASE_CONFIG_NEW` 中的比对连接，不约束微服务自身的 `spring.datasource.*` 或 Spark 元数据库的 `spark.datasource.*`。
5. `bin/start.sh` 使用 Boot PropertiesLauncher 的 `loader.path` 把 `drivers/` 加入服务类路径，并通过 `COMPARE_SPARK_JARS` 将同目录 JAR 传给 Spark `--jars`。如直接沿用旧Spark属性文件，需要补充 `compare.spark-jars=${COMPARE_SPARK_JARS:}` 或显式填写逗号分隔的驱动绝对路径。原生驱动必须在每个 Spark 节点可读，Driver和Executor节点必须能访问原库、目标库、元数据库。
6. 元库凭据及源库凭据保持原加密协议；例子中的环境变量如下，由部署环境设置真实值。也可写入发布目录的 `config/bd.env`，根目录 `start.sh` 会通过 `bin/start.sh` 自动加载：

### GDB 控制面与 GDB 比对连接

需要让 bd 控制面运行在 GDB 时，将 `BD_METADATA_DB_TYPE` 设为 `GDB`，使用 `config/application-gdb.properties.example` 的 MySQL 兼容 URL，并把现场提供的 `gdb_mysql-connector-java-5.1.46.jar`（或同版本厂商驱动）放入 `drivers/`。默认驱动类为 `com.mysql.jdbc.Driver`；如果厂商驱动使用其他类名或 URL 前缀，只修改 `TSS_METADATA_DRIVER`、`TSS_METADATA_URL` 和 `SPARK_GDB_JDBC_URL_PREFIXES`。

GDB 控制面首次部署执行 `sql/create_bcomp_gdb.sql`；已有环境按停服务、排空 Spark 后执行对应 `sql/*_gdb.sql` 增量脚本。应用启动会校验 `BD_METADATA_DB_TYPE` 与实际 JDBC 产品是否匹配，GDB 不需要 `currentSchema`；GaussDB/PostgreSQL 连接仍必须提供非空 `currentSchema`。应用不会自动执行 DDL。

任务两侧连接可以独立选择 GDB 或 GaussDB，支持 GDB-GDB、GDB-GaussDB、GaussDB-GDB 和 GaussDB-GaussDB。手工编辑时自动读取源主表的主键和唯一索引并按完整候选生成 `FIELD_INDEX_FLAG='1'`。批量导入的脚本仍须自带完整业务键。GDB 分区读取使用 MySQL 兼容 CRC32 HASH，服务会把同一驱动 JAR 传给 Spark Driver 和 Executor。

部署验收顺序：停止旧 bd 并确认在途 Spark 已结束 → 创建/升级 GDB 元数据库 → 将 GDB 驱动放入服务和 Spark 节点的 `drivers/` → 设置类型、URL、驱动和凭据 → 页面分别测试元库及两侧业务连接 → 用小表执行一笔 GDB-GDB 和一笔混合数据库任务 → 检查 `BCOMP_READ_MODE` 后再恢复正常调度。回滚时先停新服务并确认 Spark 终态，再恢复旧服务和旧 GaussDB 配置；不要让旧 Spark JAR 读取新 GDB 控制面脚本。

```bash
export JAVA_HOME=/path/to/jdk17
export SPARK_HOME=/path/to/spark-3.5.3-bin-hadoop3
export SPARK_MASTER=spark://your-spark-master:7077
export TSS_METADATA_URL='jdbc:your-metadata-url'
export TSS_METADATA_USER='your-user'
read -r -s -p 'Jasypt 口令：' JASYPT_ENCRYPTOR_PASSWORD; export JASYPT_ENCRYPTOR_PASSWORD
export TSS_METADATA_PASSWORD='ENC(your-encrypted-password)'
export TSS_METADATA_DRIVER='your.driver.Class'
./start.sh
```

根目录 `start.sh` 后台启动服务，将PID写入 `bd.pid`，控制台日志写入 `logs/bd-console.log`。执行 `./stop.sh` 发送 `SIGTERM` 并等待优雅退出；等待时间默认120秒，可通过 `BD_STOP_TIMEOUT_SECONDS` 调整，超时后不会自动强杀Spark作业。`bin/start.sh` 保留为前台启动入口，适合交给systemd等进程管理器。

内网正式构建默认使用 BES Lite Starter `3.x-11.5.0.004`，并从内网 Maven 仓库解析该厂商制品；Web Starter 已排除内嵌 Tomcat。外网本地没有 BES 制品时可用 `mvn -Plocal-servlet-tests -Dgauss-jdbc.version=6.0.0 verify` 验证业务逻辑，该 profile 只在测试范围加入 Tomcat，不能作为 BES 发布物。内网用默认 profile 构建后，先检查服务 JAR 中存在 BES Starter 且没有 Tomcat，再启动验证页面和 API。

元数据库密码在 `config/bd.env` 中使用 `TSS_METADATA_PASSWORD='ENC(...)'`；`JASYPT_ENCRYPTOR_PASSWORD` 由外部运行环境注入，不能放进 `bd.env`、源码或源码包。可在部署目录执行 `bin/encrypt-password.sh`，按提示输入明文密码，将输出密文填入 `bd.env`。加密与解密必须使用同一口令；脚本采用 Jasypt 3.0.5 的 `PBEWITHHMACSHA512ANDAES_256`、随机盐与 IV。启动时会检查密文格式及解密口令是否存在，不会输出密码。`spark.datasource.password` 引用同一个已解密的元库密码。业务库连接密码仍沿用表内现有 AES 协议，不能把这两种密文格式混用。

若要清空全部比对运行记录，先在部署目录执行 `./stop.sh`，再到 Spark Master / YARN 确认本服务提交的比对应用均已结束。随后连接 **bd 元数据库**（使用与服务相同的 schema）执行 `sql/clear_bcomp_runtime_data_new.sql`。脚本清空任务、批次、结果汇总和差异明细及全量暂存表，保留核对配置、字段规则及数据库连接；SQL 末尾会查询各表的剩余行数。确认全为 0 后再执行 `./start.sh`。此操作会永久删除历史运行记录，执行前可先备份元数据库。

新服务也支持常规 `spring.datasource.url/username/password/driver-class-name`；若采用这组属性，`password` 同样必须填写 Jasypt `ENC(...)` 密文。元库连接池改为 Hikari；兼容原动态数据源主库键和 `max-active`，其余 Druid 特有监控/过滤器配置不生效。新增连接池调优使用 `spring.datasource.hikari.*` 中文档支持的 `maximum-pool-size`、`minimum-idle`、`connection-timeout`。

Spark写任务/结果的 `spark.datasource.*` 和服务元数据源**必须指向同一逻辑库**。原Spark资源参数值保留在示例中，仅作为原配置记录，不代表适合当前服务器或保证2000万行安全。`maxPoolSize=1`表示一次一个Spark作业；并发数是每个服务实例的并发，实例数增加会叠加。

管理台连接测试默认超时10秒、每个服务实例最多4个并发，可通过 `compare.database-test-timeout-seconds` 和 `compare.database-test-max-concurrency` 调整。测试只建立一条 JDBC 连接、调用标准有效性检查并读取产品/版本，不执行配置 SQL。驱动缺失、超时和连接失败只返回稳定错误分类，不回显 URL、用户、密码或驱动异常原文。`currentSchema` 校验只能保证 URL 明确选择 schema，不能替代现场网络、TLS、账号权限和真实 GaussDB 连接测试。

有现场测试库时，可显式执行真实 GaussDB 探测；以下变量只在当前命令进程中读取，不写入仓库或测试报告：

```bash
GAUSSDB_TEST_URL='jdbc:postgresql://host:port/database' \
GAUSSDB_TEST_USER='compare_user' \
GAUSSDB_TEST_PASSWORD='request-only-password' \
GAUSSDB_TEST_DRIVER='org.postgresql.Driver' \
JAVA_HOME=/path/to/jdk17 \
mvn -pl compare-service -Dtest=GaussDbConnectionIntegrationTest test
```

未提供 URL、用户或密码时该测试自动跳过。现场验收仍需在与生产相同的网络、TLS、驱动版本和 Spark 节点条件下完成一次连接测试与最小核对任务。

## 原接口

| 请求 | 响应 |
|---|---|
| `GET /tss/runStatus` | 字符串 `0/1/2/3/4` = 停止/启动中/运行中/停止中/失败 |
| `POST /api/cache/refresh` | HTTP200，JSON `{"code":200,"msg":"刷新成功"}`；失败业务码500 |

状态值以原枚举为准，原控制器注释的0/1/2说明不准确。关闭轮询时，运行状态2仍表示服务已启动，并不表示正在执行任务。

刷新等待当前作业结束，最多 `compare.refresh-timeout-seconds=300` 秒；超时或加载异常保留旧快照，工作线程继续运行。快照覆盖配置名称与数据库连接；SQL按任务读取，字段/枚举/分片仍由Spark按原逻辑读取。管理台创建任务仍写原任务表并沿用状态1；同一 `(BCOMP_INDEX,TASK_BUSI_DATE,TASK_BATCH)` 已存在时拒绝重复创建。

## 接入 Axon 生成的配置脚本

Axon 的数据库比对配置版本可生成本服务直接消费的 `TSS_BCOMP_CONF_NEW`、`TSS_BCOMP_FIELD_NEW`、`TSS_BCOMP_TABLE_SQL_NEW` 数据脚本。脚本只使用既有表和字段，不创建或修改生产表结构。管理台“核对配置 → 导入 Axon 配置”负责校验和执行该固定格式，不提供通用 SQL 控制台。

Axon 自定义 SQL 含反斜杠时，导出的 `orig_sql`、`dest_sql` 使用 `CONVERT(0x... USING utf8mb4)` 保存 UTF-8 正文。通过管理台导入时，服务严格解码十六进制内容，并用 JDBC 参数保存两侧查询。普通字符串形式的查询也按标准 SQL 单引号规则解析后参数化保存，反斜杠、中文、引号和换行均保留原值。此兼容修复随 bd 服务升级生效，可重新导入原下载脚本。

上线按以下顺序操作：

1. 暂停或处理状态1（等待中）任务，并等待状态2（运行中）任务结束；导入接口发现任一活动任务会返回 `CONFIG_IMPORT_TASKS_ACTIVE`，不会改变配置。
2. 核对生产库数据库连接编号：老系统必须为 `DATABASE_ID=1`，新系统必须为 `DATABASE_ID=2`；Axon 生成的表 SQL 固定引用这两个编号。
3. 在 Axon 生成不可变版本并下载 SQL，审核表名、字段顺序、主键标记、字段类型、筛选条件和限制条数；打开“核对配置 → 导入 Axon 配置”，上传文件或粘贴脚本并确认整体替换。
4. 后端只允许 Axon 固定的事务、三表清空和三表 INSERT，默认最大 50 MiB；所有写入在应用事务内完成，成功后自动刷新缓存。若页面显示“配置已导入，但缓存刷新失败”，三表数据已经提交，应点击“重试刷新缓存”，不要重复导入同一脚本。

每次管理台导入通过全部校验后，会在同一事务清理七自然日保留期外的历史结果与样本：按每日结果的实际 `PUBLISHED_AT` 和服务时区保留今天及前六日，截止时刻及之后保留，最近重跑旧业务日期产生的新结果仍保留。过期的每日汇总、关联差异明细、字段组合统计和字段差异计数一并删除，覆盖本次导入后已不存在的旧配置编号；任务、批次及批次项历史保留。旧版无 `RESULT_DATE` 的明细只有在能精确关联已结束任务、且结束时间可靠并已过期时才清理，孤立或时间无法确认的记录保留。

导入页会说明保留今天及前六个自然日的规则，并在成功后展示截止时间和实际删除数量。解析、校验或清理执行失败时，配置变更与结果删除共同回滚；提交后的缓存刷新失败不会撤销清理。导入与定时清理使用同一发布时间截止边界：定时普通模式只清样本、保留汇总和字段统计，导入仍清理过期普通每日结果及关联统计。旧 `BD_DIFF_RETENTION_DAYS` 和 `compare.result.retention-days` 已忽略，现场旧键无需删除。升级步骤见[统一七自然日保留说明](docs/migration/seven-natural-day-retention.md)。
5. 先创建一笔已知小表任务，确认两侧读取、timestamp/date 字符串判定和差异分页结果，再逐步恢复批量任务。

脚本大小可通过 `compare.config-import-max-bytes` 调整，同时应把 `spring.servlet.multipart.max-file-size` 和 `spring.servlet.multipart.max-request-size` 设为不小于该值。默认分别为 50 MiB 和 51 MiB。

### 导出 TSS 配置前处理校验清单

1. 在「核对工作台」点「导出 TSS 配置」。服务检查当前所有已保存的库表配置，含从 Axon 导入、复制和历史未编辑的配置。同表的多个固定标识分别检查。检查使用各自已保存的两侧连接，和批次临时选择的数据库无关。
2. 两侧必须可连接，具备执行计划及读取表结构的权限。服务复用编辑保存时的只读 SQL、主表、投影列、结果别名和主键或唯一索引规则，分别执行 EXPLAIN 并读取零行元数据。已保存的字段规则必须与结果字段一致，已勾选的业务键须匹配完整的一组候选。按名称匹配时仍允许历史位置为空，按位置匹配时还会核对两侧实际列序。
3. 任一配置未通过时不生成 SQL。工作台列出全部失败配置及各自首个阻塞原因，可按领域、修订人分派「下载清单」生成的 UTF-8 CSV。清单只反映本次检查，刷新页面前请先下载。点击「编辑」在新标签页修改，按需重新解析 SQL、选择业务键并保存。
4. 回到原工作台点「重新校验并导出」。所有配置通过后下载原格式的 `bd-tss-config.sql`，用于 Axon 登记回补。若校验期间配置或数据库连接改变，请重新导出。导出不会重写保存内容、执行 Spark 或写入业务问题库。

清单只显示可用于分派的错误说明。需要查看数据库诊断时，打开对应配置并点击「解析 SQL」。遇到旧配置可以按下表处理。

| 校验提示 | 处理方式 |
| --- | --- |
| 字段名为空或重复 | 点击「从 SQL 重新生成字段」。系统只沿用名称可唯一匹配的规则，核对字段类型和业务键后再保存。 |
| 物理表回查映射损坏 | 重新填写映射，或勾选「确认恢复自动识别」再保存。查看和解析不会清空原设置。 |
| 同一来源表的固定标识重复 | 根据配置编号核对原登记或导入脚本。同表多个不同标识可以正常导出。 |
| 编号超出编辑范围 | 清单保留精确编号。请由管理员按完整编号核对原登记，避免浏览器将长整数舍入后误改其他配置。 |

升级 BD 服务和配套前端即可，无需新增表或更换 Spark JAR。EXPLAIN 不能保证运行时的结果值唯一或日期子查询只返回一行。Axon 仍需独立核验母库表结构及登记信息。

### 配置主键哈希读取分区

在 bd 管理台单张表的配置编辑页设置“最大 HASH 分区数”，范围为 **1～256 的整数，默认 64**。每次运行仍精确统计两侧本次 SQL，以较大侧每百万行一档向上取二次幂，再与本表上限取较小值。例如 300 万行、上限 128 时用 4 分区；2 亿行、上限 100 时用 100 分区；空表用 1 分区。提高上限不会强制小表使用更多分区。两侧使用相同的实际分区数。

该上限独立保存为 `BCOMP_MAX_PARTITION_NUM`，不复用历史 `BCOMP_PARTITION_NUM`。新建配置默认 64；复制配置继承上限。旧 8/10/11/13 列 Axon 导入格式仍兼容：相同配置编号保留 bd 已设置的上限，新编号默认 64；旧客户端修改配置遗漏该字段时保留原值。

Axon 命名方案的新 14 列主配置在原 13 列末尾追加 `bcomp_max_partition_num`，必须显式填写 1～256 的整数。新格式按脚本值覆盖已有上限（包括显式 64），不再恢复旧值；混合新旧主配置 INSERT 时逐条按是否声明该列处理。其余字段表、两侧 SQL、语句顺序及任意 SQL 拒绝规则保持。可对照 `compare-service/src/test/resources/axon-named-max-partition-config.sql` 的复合主键示例。

固定文本列中的单引号字面量和严格的 `CONVERT(0x… USING utf8mb4)` UTF-8 编码均先解码，再通过 JDBC 参数绑定保存，保留中文、引号、换行与反斜杠，不依赖 MySQL 转义模式或在 GaussDB 执行 `CONVERT`。数值列不接受该表达式，HASH 策略解码后仍必须为 HASH；任意其他函数、字符集、无效 UTF-8 或 NUL 仍被拒绝，整笔导入回滚。

已有环境升级：先停止 bd 并确认在途 Spark 作业结束，在服务和 Spark 使用的同一元数据库/schema 执行一次增量脚本：GaussDB/PostgreSQL 使用 `sql/add_bcomp_max_partition_num_new.sql`；GDB/MySQL 使用 `sql/add_bcomp_max_partition_num_gdb.sql`。旧配置上限初始化为 64，保留原配置与结果。先检查列是否已存在，部分执行后不要直接重跑；GDB/MySQL DDL 会隐式提交。随后同步部署新版服务、Spark JAR 和服务内嵌前端。全新空库使用最新 `create_bcomp_new.sql` 或 `create_bcomp_gdb.sql`。应用不自动执行迁移；缺列会明确失败。

Axon-link 样本上限仍可由授权人员配置（-1 保存全部差异行，0 只保存汇总，1–10000 抽样，默认 100）。Axon 后端部署属性 `replay-database-comparison.partition-admin-emp-nos` 指定授权工号名单，默认空名单。Axon 历史分区数接口和字段只作兼容，不能影响 bd 的实际运行分区数。

样本上限进入不可变版本快照。新 SQL 在 `TSS_BCOMP_CONF_NEW` 的原 8 列之后追加 `bcomp_partition_num,bcomp_shard_strategy,bcomp_sample_limit`，值为兼容值 1、`'HASH'` 和表级差异保存策略（-1 全量、0 汇总、1–10000 抽样，Axon 新建配置默认 100）；业务键仍通过 `TSS_BCOMP_FIELD_NEW.FIELD_INDEX_FLAG` 指定，包含全部联合主键，不需要分区字段标记。新版导出还在末尾追加 `reviser_name,reviser_username` 两列，形成 13 列脚本；两列允许 NULL 或最长 100 字符的修订人姓名、用户名。比对端兼容原 8 列、前版 10 列、11 列及新版 13 列脚本，新格式的非法兼容列值、样本上限、非 HASH 策略或缺失业务键会使整批导入回滚。旧脚本缺少分区数时默认 1，同样执行主键 HASH；运行时不会按这个列值确定实际分区数；全部表配置都必须包含主键。

导入新脚本前，目标元数据库必须已具备 `TSS_BCOMP_CONF_NEW.BCOMP_PARTITION_NUM`、`BCOMP_SHARD_STRATEGY` 和 nullable 的 `BCOMP_SAMPLE_LIMIT` 列（策略列需能保存 `HASH`）；已有元数据库先执行 `sql/add_bcomp_sample_limit_new.sql`，旧行保持 NULL，不回填默认值；应用不会自动修改生产表结构。旧版 Spark 不识别此哈希策略，必须同步升级服务和 Spark 作业 JAR，再使用新版脚本。历史版本已经生成的 SQL 保持不变；样本上限调整需生成新版本。

修订人字段升级适用于已有 `_NEW` 元数据库。先停止 bd 并确认全部在途 Spark 作业已结束，再连接服务与 Spark 使用的同一元数据库。GaussDB 设置正确 `search_path` 后执行 `sql/add_bcomp_reviser_new.sql`；GDB/MySQL 选择正确数据库后执行 `sql/add_bcomp_reviser_gdb.sql`。确认 `TSS_BCOMP_CONF_NEW` 已有 nullable 的 `REVISER_NAME VARCHAR(100)`、`REVISER_USERNAME VARCHAR(100)`，再启动新版服务并导入 13 列脚本。两种增量脚本均保留已有配置，旧行两列为 NULL；按实际结构执行一次，部分执行后应先检查列是否存在。GDB/MySQL DDL 会隐式提交，不能依靠事务回滚升级。新建环境直接执行对应的最新 `create_bcomp_new.sql` 或 `create_bcomp_gdb.sql`，无需另跑修订人增量脚本。

`HASH` 分区数为 1 时使用单分区读取；大于 1 时在数据库查询中按完整业务键生成互斥的哈希条件，由 Spark JDBC 并行读取各片，再执行既有核对逻辑。每侧实际读取方式写入 `BCOMP_READ_MODE`（目标列存在时）。不支持的数据库方言或不可用的哈希函数会明确失败，不自动伪装成单分区成功。

哈希分片只保证按谓词划分读取集合，不保证行数严格相等，也不保证提升速度：哈希条件可能让数据库为每片全表扫描。源数据应在核对期间保持稳定，分区读取不提供跨库统一快照。现场需要检查查询计划、JDBC 流式读取、数据库连接容量和集群资源；本地 H2/Spark 测试不代替厂商数据库压测。

### 如何定位一张表慢在哪一步

更新 `app_resource` 指向的 Spark 作业 JAR 后，在 Spark Driver 的 INFO 日志中搜索 `compareTiming`，用 `batch`、`bcompIndex`、`taskDate` 和 `timeNode` 定位任务。每次运行最多新增一条结束摘要。用 `applicationId` 对照 Spark UI，全量模式还可按 `runId` 查看已有的 `fullSample` 明细。默认 client 模式且 `SPARK_LOG_FLAG=true` 时，可在服务收集的 Spark 日志中搜索。无须升级表结构或服务。

先看 `state`。失败时 `failedAt` 保留最先出错的阶段，后续清理耗时单列。成功时先比较下表中各段耗时，单位为毫秒。`totalMs` 从 Driver 开始处理任务算到 Spark 会话关闭，包含提交与清理，排队及启动 Driver 进程的时间另看服务日志。

| 执行段 | 摘要字段 | 观察重点 |
|---|---|---|
| 准备 | `initMs`、`metadataMs`、`batchConfigMs`、`prepareStorageMs`、`fieldsMs`、`resolveFieldsMs` | Spark 初始化、元库配置、全量存储准备、加载与解析字段 |
| 数据量及计划 | `countAMs`、`countBMs`、`planReadMs`、`writeReadModeMs`、`buildRddMs` | 两侧串行 COUNT 含建连。结合 `rowsA`、`rowsB`、`readPartitions` 检查取数规模。构建 RDD 时尚未分片读取全表 |
| 普通样本 | `patternPassMs`、`samplePassMs` | 首遍含取数、Shuffle 和字段组合统计，第二遍从缓存比较和采样 |
| 全量差异 | `stageFullMs` | 从登记暂存到收齐获胜分区，含读取、Shuffle、比较和暂存 |
| 发布与收尾 | `publishMs`、`cleanupMs`、`failureReportMs`、`closeMs` | 结果发布、全量暂存清理、失败回写和会话关闭 |

**下列细项已包含在上表的阶段内，可能并行，不能直接相加。**

- `readAStageMs`、`readBStageMs` 包括分片取数、键转换、局部合并及首次 Shuffle 写入，无法单独代表数据库 SQL 执行时间。`shuffleStageMaxMs` 是其余中间 Shuffle 阶段的峰值，`groupStageMaxMs` 是包含最终分组 RDD 的阶段峰值，可能包括暂存或采样。每类记录最长成功尝试，配套的 `Id` 对应 Spark UI 的 Stage ID。
- 全量的 `writerJdbcMaxMs` 取获胜分区中累计 JDBC 用时最大的一份，`writerPartition` 标识该分区。`writerExecuteMs` 和 `writerCommitMs` 分别为该分区成功批次的执行含清批、提交用时。JSON 构造与逐行绑定不在其中。
- 发布较慢时，依次看 `lockTaskMs`、`lockResultMs`、`writeSummaryMs`，普通样本看 `writeSamplesMs`，全量看 `verifyStageMs`、`copyToArchiveMs` 和 `writeFieldPatternsMs`，最后看 `commitPublicationMs` 或 `rollbackPublicationMs`。

毫秒向下取整。未执行或没有收到完成事件的阶段可能省略。强制终止进程可能没有结束摘要。统计不新增 SQL、Spark 作业、逐行计时或逐批日志。若要做开关对照，在提交端实际使用的 Spark `spark-defaults.conf` 中设置 `spark.compare.timing.enabled false`，对新作业生效，恢复时删除该行。该开关通过 Spark 作业配置传递，在会话创建后读取，直接写入 BD 的 Spring 配置不会传给作业。保持相同核对日期、数据、并发与资源，交替开关多次比较。

### 长任务的元数据库连接

Spark Driver 按阶段创建、关闭元数据库连接：启动时读取分区/样本上限及结果上下文后关闭；计划完成后用独立短连接尽力回写读取策略；两遍计算完成后再新建连接发布结果。两侧 COUNT 和分布式计算期间不持有这些 Driver 元库连接，避免长任务完成后复用已被数据库或网络设备清理的空闲连接。服务的 Hikari 参数不管理这些 Spark JDBC 连接。

汇总、样本、字段统计和任务完成仍在同一发布事务内提交。发布开始后遇到连接或提交异常不自动重放事务；已提交成功或已取消的任务不会被失败回写覆盖。Driver 失败日志包含固定阶段，SQLException 摘要可包含合法 SQLState，不输出原始 JDBC 错误消息、SQL 或凭据。Spark `FINISHED` 仍需结合任务表确认发布结果。

本次连接生命周期修复只需重新构建、替换 Spark 作业 JAR，无新增 SQL 或前端/服务配置项。先停止领取新任务并等待在途作业结束，确认生效的 `app_resource` 指向新 JAR，再发起任务。现场 EOF 的具体断链原因仍需数据库/网络日志核对。

## 切换及回滚

1. 停止原服务的库表调度，并等待其在途 Spark 作业结束。**不能让未改造的原调度器与新服务同时领取同一批任务**；新服务的条件更新无法约束旧服务的非原子领取。若旧服务还必须跑文件任务，需要在旧服务单独实现类型过滤后再并行运行，本次没有改动源工程。
2. 检查并处理遗留状态2任务；新服务不会自动重置、清理明细或重跑它们。人工重跑前先确认Spark应用已停止，以及原明细是否需要按现有流程清理。
3. 核对 `(BCOMP_INDEX,TASK_BUSI_DATE,TASK_BATCH)` 对应唯一任务行。原Spark最终更新缺少时点条件，新服务跳过三元身份重复的任务，避免跨时点误写；不自动修改任何行或增加约束。
4. 初次启动可设 `tssveritask.executor.thread.enable=false`，检查两个接口及缓存读取，确认后改为true并重启。先用已知小表验证真实GaussDB、业务SQL及结果查询页面，再逐步扩大数据量。
5. 回滚时停止新服务并等待/核实在途Spark终止，再启动旧服务；如果已经导入 `HASH` 配置，必须先恢复旧版可识别的配置脚本，不能让旧 Spark 作业继续使用新策略。应用本身不执行生产 DDL。

`SIGTERM`先停止领取、等待 `awaitTerminationSeconds`，超过宽限后中断等待并请求终止Spark进程。默认采用client部署；cluster模式下SparkLauncher的kill不等于资源管理器保证应用已停止，回滚/重试前必须确认集群应用终态。容器强杀或机器故障不会自动恢复状态2任务。

## 保留的旧问题与验证范围

本次是兼容拆分，**没有将“20分钟OOM”或“GaussDB timestamp显示一致”判定为已修复**。Spark仍存在同业务键整组列表、每分区规则加载、驱动游标行为、批量写异常处理等风险；大量差异仍直接写关系库。没有把2000万行业务数据加载进新服务，但Spark本身仍需容量验证。SQL AQE并不消除RDD cogroup的热点键。

日期解析、数值归一化、忽略值匹配、重复键的MD5比较、任务统计更新和失败处理保持原实现，因此既有行为和缺陷一起保留。源作业部分入库异常会吞掉、Spark重试可能重复插入明细；新服务的终态检查不能证明每一条明细都落库。后续应独立修复并做结果回归。

没有真实GaussDB/Spark集群、现场配置和OOM日志，本地测试不能代替现场驱动兼容验证、全量性能压测。21参数为了兼容包含连接密码，虽然去除了主动打印，仍需限制操作系统进程信息和Spark作业详情的访问。


## 九张业务表隔离部署

执行 `sql/create_bcomp_new.sql` 创建十九张空 `_NEW` 表，先设置与服务和 Spark 元数据库一致的 search_path。旧表及其数据不变，不自动迁移。SQL/明细正文使用 TEXT，支持宽表配置。

停止 bd 并等待在途 Spark 作业结束后，同步替换 service 和 Spark 两个 JAR。在数据库连接页面重新维护连接（Axon 脚本使用 ID 1 和 2），从 Axon 选择“新版本（_new 表）”下载并导入配置，再创建小任务测试。旧版本 SQL 不可导入本版 bd。枚举、忽略值及差异字段表均使用 `_NEW` 表；规则表初始为空，启用规则前需维护相应数据。

回滚需同时恢复两个 JAR；新表数据不会自动复制回旧表。

已执行前一版六表脚本的环境，只需补执行 `sql/add_bcomp_rule_tables_new.sql`；新环境执行完整九表脚本 `sql/create_bcomp_new.sql`。差异字段表仅保留当前代码查询依赖的 BCOMP_INDEX 列，不复制旧系统未使用的字段。

发布包包含 `config/bd.env` 占位模板与 `config/application-local.properties`。启动前替换 CHANGE_ME、SPARK_HOME 和 SPARK_MASTER，并检查 Spark 资源参数。打包脚本始终从 `.example` 生成配置，不复制开发机的真实凭据。


## 启停与 openGauss 驱动检查

启停脚本共用 `bin/runtime.sh` 加载 `config/bd.env`。启动前检查 JDK 17、两个 JAR、配置及驱动类；重复启动不会拉起第二个实例。根 start.sh 最长等待 BD_START_WAIT_SECONDS（默认30秒）的本次启动完成日志，超时保留进程与 PID 供排查。停止脚本只对带本目录标识的服务 PID 发送 SIGTERM；不会停止 Spark Master/Worker 或旧核对服务。旧版脚本启动的进程需要先人工核对后停止，再使用新版脚本。日志按每次启动归档。

openGauss 使用 org.opengauss.Driver 和 jdbc:opengauss:，构建时自动将依赖 JAR 放入 drivers/。可执行 `bin/check-driver.sh` 离线验证驱动类和 URL 是否匹配；该检查不连接数据库。Spark 对 jdbc:opengauss 注册游标事务设置，在 fetchsize>0 时关闭自动提交。数据库版本及集群连通性仍需现场验证。


## 批量核对工作台（2026-09-22）

管理台提供核对工作台、核对批次、每日结果、全量存档、核对配置、差异规则和数据库连接。导入 Axon 后选择“发起全部比对”，统一填写业务日期，先预检再创建批次。也可在配置列表跨页勾选部分配置。全部范围由后端取全量，不受列表分页限制，单批最多 5000 项。

批次任务整体进入等待队列，按 `BD_TASK_CONCURRENCY` 对应的 Worker 并发执行（默认 1，可按资源提高）。每个 Worker 领取一张表后，先依次统计该表两侧配置 SQL 的行数，自动计算本表的 HASH 分区数，再分区读取并比对；不同 Worker 的表任务可以同时运行，不会在批次开始时集中统计全部表。`BD_TASKS_ENABLED=false` 时可创建等待任务，工作台会显示调度未启用。预检存在问题时先修复或明确排除，再重新校验；不会静默跳过。双击或网络重试会复用同一请求身份，避免重复创建。

批次详情按等待、运行、一致、有差异、执行失败、已取消分别展示。进度按已结束任务数计算。点击“停止批次”并确认后，当前批次等待或运行的任务进入取消状态，服务向其正在运行的 Spark 应用发送终止请求；其他批次和已完成结果不受影响。停止请求返回后仍应在 Spark 页面核实应用终态。重新发起失败项会建立新批次，保留原业务日期、每项核验日期和时点，使用当前配置，配置变化时提示；有差异及已取消任务不属于失败项，不覆盖旧任务与明细。批次保存任务名称和配置摘要，后续重新导入不影响历史列表。

**已有内网部署升级：先停 bd，在元数据库的正确 schema 下执行一次 `sql/add_bcomp_batch_tables_new.sql`，再替换两个应用 JAR 和前端集成版本。** 此脚本只增加 `TSS_BCOMP_BATCH_NEW`、`TSS_BCOMP_BATCH_ITEM_NEW` 两张表，不修改原九张表、不清理数据。新环境使用最新 `sql/create_bcomp_new.sql` 一次建齐十九张表；不要在已有环境重复运行完整建表脚本。应用不会自动执行 DDL。

现有单表任务仍在 `/tasks` 查询；批次页面只展示本功能创建的批次。控制面变更在单个服务实例内串行化，当前部署按单实例运行；不要同时通过另一实例或外部 SQL 修改正在使用的配置。


## 每日结果与 HASH 唯一读取方式升级

业务键可使用主键或唯一索引字段。各键分量均非空、非空白时，按业务键匹配并使用字段规则比较，完整键在任一侧重复时，按“比对键重复”统计涉及的两侧记录。任一键分量为 NULL、空串或空白时，按业务键与本次 SQL 返回的全部配置字段原始值组成整行身份，分别归并两侧出现次数，再取较小次数作为匹配数，剩余记录计入各侧独有。例如同一原始行在原侧出现 5 次、目标侧出现 3 次，统计为匹配 3 条、原侧独有 2 条。空键整行计次区分 `1.0` 与 `1.00` 等不同原始表示。NULL、空串及字面字符串 `null` 分别编码；样本保留原业务键，相同业务键的差额行按所选模式保存。

已部署环境先停止服务并等待所有 Spark 作业结束，在元数据库对应 schema 执行 `sql/add_bcomp_daily_results_new.sql`；首次空库使用 `sql/create_bcomp_new.sql`。重新构建并同时替换服务和 Spark 两个 JAR，保留现场连接、驱动及密码配置。

运行时先读取并校验本表 `BCOMP_MAX_PARTITION_NUM`（默认 64，允许 1～256 整数），再统计两侧本次 SQL 的准确行数，取较大值，按每 100 万行一档向上取二次幂，最后受本表上限约束。两侧使用相同分区数和全部 `FIELD_INDEX_FLAG=1` 字段组成的主键做 HASH。统计或上限读取失败直接使任务失败。`BCOMP_PARTITION_NUM` 仅作历史脚本兼容，运行时忽略。RANGE、NTILE 和分区字段选择已删除。旧策略列和分区标记列只为兼容旧导入格式保留，不能改变读取策略；保存/导入时分区标记清零。旧配置无需单独修改策略值。

每日结果按配置编号和核对业务日期保留最近一次成功执行。业务日期优先取 VERIFY_BUSINESS_DATE，否则取 TASK_BUSI_DATE。各模式均统计全量。表级 `BCOMP_SAMPLE_LIMIT` 为 NULL 时使用 `BD_DIFF_DETAIL_LIMIT`（0–10000，默认 100），0 只保存汇总，1–10000 保存限额样本。样本模式按两侧独有类别和主要字段组合取样，组合样本合计最多 20000 条。

显式填写 -1 时，执行器按分区分批保存全部差异，正式存档与每日结果、临时写入表独立。每个全量配置自动创建专表 `TSS_BCOMP_FD_<配置编号>`，保存、复制、导入、启动扫描及Spark执行前均自动检查，无需逐配置编写DDL；旧共享存档按冻结存储版本兼容。每次成功执行各存一版，同日重跑保留前版。完整原始值按本次配置字段顺序保存，包含主键、相同值和忽略字段；页面投影仍限制字段数及单值长度，过滤始终读取完整值。普通样本、全量存档及其过滤版本统一按原发布日保留今天及前六个自然日，到期读取立即生效，定时及 Axon 导入按各自范围物理清理，任务/批次、规则与绑定保留。旧保留天数配置不再生效，详见[统一七自然日保留说明](docs/migration/seven-natural-day-retention.md)。

配置编辑页支持沿用全局、只存汇总、限量抽样和全量差异。只有显式全量配置支持绑定多条 SQL 忽略条件。每日结果、全量存档的当前差异明细、差异量、字段统计与导出均来自对应配置专表，规则变更后下一次读取自动生效；可切换未忽略原始及手动历史版本。默认按字段豁免，可显式整行排除，不改写核对时输入量及任务/批次执行历史。已绑定规则时退出全量须先全部解绑。初次升级增加八张基础表、暂存两列及每日汇总来源标记；专表修订增加归档头存储版本列，早期环境须同时升级服务、Spark和前端；已有专表结构的实时统计修订无需新增DDL或必填配置。见[全量存档与规则过滤升级](docs/migration/full-archive-rules.md)。旧DTL结果没有完整原值；旧共享存档保留已有原值及手动历史读取，但须重新核对生成专表存档后才支持实时统计。

**差异规则 SQL 条件长度**

新建和编辑规则支持最多 65,536 个 UTF-16 单元（普通汉字计 1，部分表情计 2）。页面按去掉首尾空白后的条件计数，超限会保留全文并提示。规则名仍限 200，表达式仍限 1,024 个节点及 64 层。导出过滤统计时，超过 Excel 单格上限的条件从“条件”列开始，按“条件（续 1）”等列的序号拼接即可还原。

按标准脚本建库的环境已使用 TEXT（GaussDB）或 LONGTEXT（GDB）。只需升级含管理台的 BD 服务包，无需改表、重存规则、重新比对或更新 Spark。已有绑定和历史过滤版本保持不变。若要回滚到旧服务，请先检查并处理超过 8,192 个字符的新条件，旧版本无法校验这些条件。

**重新比对后检查差异规则**

1. 修改核对 SQL 并重新比对后，打开「每日结果」或「全量存档」。悬停「规则失效」查看字段，点击查看完整清单。「差异规则」按绑定配置最近一次可用的全量存档检查，多个配置分别列出编号和发布时间。
2. 当条件列不存在、字段类型与条件不匹配或任一豁免目标缺失时，本次跳过整条规则。其余规则继续执行。全部失效时保留原始差异。未命中表示规则已执行且命中 0 行。规则失效时命中列显示“—”。
3. 在当前版本点击「编辑当前规则」，修改条件、豁免字段或绑定配置，校验并保存。重新打开结果即可按新规则计算。若须恢复 SQL 中的列，请修改核对配置后重新比对。系统不会停用共享规则或改写历史过滤版本。
4. 「导出报表」有失效项时增加「失效规则」页，「导出过滤统计」在「规则命中」页列出执行状态和原因。原始视图不应用规则。存档损坏、执行中断或逐行计算报错仍会终止本次计算，避免发布部分结果。

已使用全量专表的环境仅需更新包含前端的 BD 服务包，无需改表或更新 Spark。仅失效版本会在规则快照中增加 `invalidReason`，旧服务可能无法读取该属性，升级前请备份元库。

**升级全量明细**。先停服务并等待在途 Spark 作业完成。备份元库后，GaussDB 运行 `sql/add_bcomp_full_details_new.sql`，GDB/MySQL 运行 `sql/add_bcomp_full_details_gdb.sql`。它们将三类已存数量、组合样本数、折叠种数和明细序号扩为 BIGINT，创建全量运行、暂存、获胜分区三张表。GDB/MySQL DDL 会隐式提交，若执行中断需核对已完成的语句。空库直接使用对应的最新建表脚本。升级完成后同时替换 service、Spark JAR 与内嵌管理台，再导入带 -1 的脚本。老版本 Spark 会拒绝该值。

每张全量表最多分配 4 个逻辑写分区，每个任务尝试使用 1 个 JDBC 连接，重试或推测执行时尝试可短暂重叠。Driver 只接收各分区的尝试标识、分类与字段计数。元库需为全部暂存明细、同日旧/新结果和事务日志预留空间。成功、失败均清理本次暂存；服务定时回收已终止或消失任务的遗留暂存。

已部署环境在每日结果表已经建好的前提下，先停止 bd 并等待 Spark 作业结束，在同一个元数据库 schema 执行一次 `sql/add_bcomp_field_patterns_new.sql`，再同时替换服务与 Spark JAR。首次空库直接运行最新 `sql/create_bcomp_new.sql`，无需执行增量脚本。Axon-link 数据库升级使用其 `V76__replay_db_compare_sample_limit_default_100.sql`，只改变以后新建行的默认值，不改已有配置及历史版本。旧每日结果无法从有限样本反推完整字段组合，需按业务日期重跑后才显示组合汇总。

页面“每日结果”展示连接名称和全量统计。仅一侧存在的样本直接按字段宽表展示，默认一页最多100条；字段不同按完整组合展示准确数量，抽样模式默认展开差异最多的组合，全量模式默认展开全部字段差异行，在下方直接并列显示每个字段的两侧值。字段表头优先使用执行时 `FIELD_MEMO` 的中文快照，旧样本没有中文快照时显示技术字段名。样本过宽会标记截断，核对仍使用完整值；超过100条已保存样本时分页。当前部署仍按单服务实例运行；真实内网 Gauss 和 Spark 集群需要现场验收。

## 每日结果报表导出恢复

“每日结果”页面右上角提供“导出报表”。报表包含“领域汇总”“表明细”“表字段明细”三个 Sheet，表及字段明细包含本次成功结果的负责人快照。导出使用已查询的业务日期，包含该日期全部成功结果，页面分页和筛选条件仅影响列表。日期尚无成功结果时，点击导出会返回提示。

普通抽样模式由新版Spark按全部字段差异行累计各字段出现次数，涵盖被折叠的字段组合，样本过期后仍可导出；历史结果有完整组合统计时可以精确回退，存在折叠或缺少完整统计时返回 `FIELD_COUNTS_UNAVAILABLE`，须重跑对应日期。新版全量专表模式从保留期内的实际差异及规则版本导出，过期后不以冻结快照替代当前统计。

已有库需要补齐 `TSS_BCOMP_FIELD_COUNT_NEW`，以及结果表的 `FIELD_COUNTS_VERSION`、`FIELD_COUNTS_SIZE`、`REVISER_NAME`、`REVISER_USERNAME`。GaussDB 使用 `sql/add_bcomp_field_counts_new.sql` 和 `sql/add_bcomp_result_reviser_new.sql`，GDB/MySQL 使用对应 `_gdb.sql`。升级前检查实际结构，执行缺失的迁移，同时部署 service、Spark JAR 和内嵌前端。新建库直接使用最新完整建表脚本。操作顺序见 [内网源码构建说明](docs/migration/intranet-build.md)。

### 同表多配置与永久编号

Axon NEW17 脚本保留 `BCOMP_NAME` 为固定配置标识（例如 `a`、`a_1`），追加真实表名、可读配置名称和查询条件。两条配置可以查询同一张真实表，各自保存 SQL、字段统计和每日最后一次成功结果；条件重叠的记录分别计算。

**请通过管理台“导入 Axon 配置”或 `/api/configurations/import` 上传脚本。** 脚本中的 `bcomp_index` 只负责包内三表关联；BD 按固定标识永久映射为内部编号。直接向元数据库执行替换脚本会绕开这项映射，不能保证历史隔离。旧8/10/11/13/14列NEW文件继续可导入。

升级前停止等待和运行任务，先按元数据库类型执行一次 `sql/add_bcomp_configuration_identity_new.sql`（PostgreSQL/Gauss）或 `sql/add_bcomp_configuration_identity_gdb.sql`（GDB/MySQL），再一起更新服务与Spark作业。GDB DDL会隐式提交，重试前应核对实际字段和表。空库使用更新后的 `create_bcomp_*`，不再重复执行增量SQL。

永久注册表 `TSS_BCOMP_CONFIG_ID_NEW` 和分配器 `TSS_BCOMP_CONFIG_ALLOC_NEW` 不可随配置替换、运行数据清理或删除配置而清空。首次导入会核对当前配置、每日结果和批次名称快照，保留所有历史引用过的编号；同一编号出现多个固定标识或同一标识出现多个编号时返回 `CONFIGURATION_IDENTITY_AMBIGUOUS`，整批回滚，需要先核对旧数据的身份关系。固定配置标识不可在编辑页改名，可读名称可编辑。

每日结果沿用 `configurationName`/`CONFIGURATION_NAME` 表示固定标识，追加 `sourceTableName`、`configurationDisplayName` 和 `configurationScope` 的执行开始快照。报表的旧“表”列仍为固定标识，原列位置保持；“表明细”和“表字段明细”尾部追加“真实表名、配置名称、查询条件”。超过Excel单格32767字符的条件带明确截断标记，数据库和API保留完整快照。


### 发起批次选择两侧数据库连接

全部/所选批次发起页只有超过两条连接时才要求选择原侧、目标侧，可按编号/名称搜索并支持超过100条连接。只有两条时隐藏选择框，沿用各核对配置原有方向（允许反向或同库）；一条连接也支持配置两侧都引用该连接，零条不能发起。选择仅对本次批次生效，不改配置默认值；任务保存连接ID/名称，执行和结果标签跟随任务快照，换连接必须重新预检。失败重发在不超过两条时沿用当前配置默认，超过两条时预填来源统一快照、旧未知记录需手选；等待/运行任务引用的实际连接不可编辑。

已有库检查并补齐 `sql/add_bcomp_task_database_context_new.sql`（Gauss/PG）或对应 `_gdb.sql` 的任务四列，已执行过无需重复迁移；保留旧任务NULL，不清历史，随后同步升级service、Spark及内嵌前端。手动API传 `originDatabaseId`/`destinationDatabaseId`，自动模式传 `useConfigurationDatabases=true` 且省略两ID。本次免选择规则没有新增SQL或环境变量，21参数不变，每日结果仍为同配置同日最后一次成功。构建、迁移与验收见 [升级说明](docs/migration/batch-database-selection.md)。

### 差异样本记录回查

每日结果和全量归档支持逐条按样本主键只读回查当前记录。单侧存在时只查该侧，字段不同时查两侧并高亮核对差异。勾选“核对 SQL 全部字段”可按原结果集顺序查看普通字段、别名和计算结果。要看主表原始列，可切换到“主表全部物理字段”。物理映射可在核对配置中维护。两侧的查询 SQL 均可展开和复制。

存量库需增加执行查询快照与可选映射两个文本列，同步升级service/Spark/内置前端；旧结果须重新核对后才能可靠回查。具体见[升级说明](docs/migration/sample-record-query.md)。

自动专表共用的JDBC工具位于 `shared/src/main/java`，通过build-helper3.4.0直接编译进两个模块；独立Spark包不依赖额外公共JAR。源码ZIP同时包含shared和新增构建插件的离线补充。

### 自定义 JOIN 的重复键结果

当同一个完整非空比对键在任意一侧出现多行时，“比对键重复”统计两侧涉及的行数。例如左侧 2 行、右侧 3 行，差异数为 5。每日结果、全量存档和报表支持这项分类。升级现有 BD 元库需要执行增量脚本，再同步替换服务和 Spark 作业包。详见[内网构建与升级步骤](docs/migration/intranet-build.md#自定义-join-与比对键重复升级)。
