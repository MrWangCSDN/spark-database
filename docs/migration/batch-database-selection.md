# 发起批次时选择两侧数据库连接

## 本版行为

“发起全部比对”和“发起所选比对”都进入原发起页，在日期上方选择原侧、目标侧连接。可按编号/名称搜索，未选齐不能预检。连接超过100条时继续读取后续页，不限于第一页。允许两侧选同一连接，SQL仍各自使用配置中的原侧/目标侧SQL。

选择只对本次批次生效，不改配置默认连接。每个任务保存两侧ID及名称快照，等待、服务重启、执行和结果展示都使用本次选择。切换连接需要重新预检。等待/运行任务引用的实际连接不允许在管理台修改。

失败重发仅在本次成功读取来源批次完整统一的连接后自动带出，允许明确改选。读取期间、失败、旧批次缺快照或不统一时不使用缓存推测，需明确选择；日期、时点仍沿用原失败任务。旧版本配置指纹不可比较时显示“历史配置版本无法比较，按当前配置执行”，不误报为已变化。非批次单任务入口保持原默认连接行为，任务详情会注明配置回退。

## 从8ab6318升级

已部署8ab6318且此前迁移完整的环境，本次只增加任务表四列，不需要清历史、重建配置或重置永久编号。先在独立目录构建，成功后再进入停服升级。

源码ZIP中的前端已放入服务resources/static，内网无需Node/npm。使用JDK17和现场原有BES制品库：

```bash
bash bin/package.sh -Pspark-3.4 -Dskip.installnodenpm=true -Dskip.npm=true clean
```

现场为Spark3.4.0时保留上述profile；其他版本先与实际集群对齐。正式构建使用默认BES和原openGauss6.0.0-htrunk8，不使用local-servlet-tests测试profile或本地测试服务JAR。

1. 停止新增任务，等待全部在途Spark结束，停止BD；备份两个JAR、现场配置及元数据库。
2. 连接服务与Spark共同使用的元数据库/schema，检查TSS_BCOMP_TASK_NEW是否已有以下四列：ORIGIN_DATABASE_ID、ORIGIN_DATABASE_NAME、DESTINATION_DATABASE_ID、DESTINATION_DATABASE_NAME。
3. 仅在尚未执行时选择一个增量：GaussDB/PostgreSQL执行`sql/add_bcomp_task_database_context_new.sql`；GDB/MySQL执行`sql/add_bcomp_task_database_context_gdb.sql`。旧行四列保持NULL，不推测历史端点。GDB DDL隐式提交，部分执行过时只补缺列。
4. 同时替换`lib/compare-service-1.0.0-SNAPSHOT.jar`和实际`app_resource`指向的Spark JAR（通常`jobs/compare-spark-1.0.0-SNAPSHOT.jar`）。服务内含新前端。旧Spark虽然接受同样21参数，但会按默认连接标注结果，不能混用。
5. 保留config/bd.env、属性、密码、Jasypt口令、驱动及Spark安装路径，按原流程启动。无需增加环境变量。浏览器强制刷新后，检查两个连接选择框、预检摘要及批次方向。

结构检查（GDB/MySQL将current_schema()改为database()）：

```sql
SELECT column_name, data_type, character_maximum_length
FROM information_schema.columns
WHERE table_schema = current_schema()
  AND LOWER(table_name) = 'tss_bcomp_task_new'
  AND LOWER(column_name) IN (
      'origin_database_id', 'origin_database_name',
      'destination_database_id', 'destination_database_name'
  )
ORDER BY column_name;
```

应返回两列BIGINT和两列VARCHAR(200)。应用不自动执行DDL，已有库不要重跑完整建表脚本。新建空库使用最新create_bcomp_new.sql/create_bcomp_gdb.sql，已经包含这四列。

## 验收

先用小配置，配置默认连接保留原1/2，发起时选择另一对连接（例如3/4）：

- 未选齐不能预检；两侧可选同一个连接；原侧/目标侧方向在预检和批次详情显示。
- 提交后任务表四列记录本次选择，配置表ORIG_DATABASE_ID/DEST_DATABASE_ID不变。
- 检查任务实际读取量、差异值及结果页的连接名称，必须对应所选连接；确认提交日志中的作业JAR路径与SHA为新版。
- 调整任何一侧使预检失效。连接在预检后被修改时提交要求重新预检。网络重试同一个已审阅请求不多建批次。
- 等待或运行时修改所选连接应提示占用；任务结束后允许修改，后续重发会重新校验该ID的当前端点。
- 新批次重发预填原选择；旧未知连接要求明确选择。旧任务不会凭当前配置伪装为已记录历史连接。

## 使用边界

当前页面连接编号支持1～9007199254740991的正整数。列表或历史编号超出浏览器可精确表示范围时会明确阻止误选，不把舍入后的编号提交给其他连接；API保持原BIGINT契约。旧连接名称为空时仍可按编号搜索其他连接，选中端点缺名称或凭据不可用时预检给出明确错误。

连接分页会检测总数变化或去重后数量不足并从第一页重读一次；仍变化时提示重新加载，不将已知不完整列表显示成完整列表。

所选连接必须能执行该配置已有SQL；不会自动改schema、表名、函数或SQL方言。现有预检检查配置和选择，不执行每张表的业务SQL，也不等价于连接测试。

每日结果仍按配置编号+结果日期保留最后一次成功。换连接对后，同配置同日的新成功会替换旧每日结果；批次/任务历史保留各次选择。不引入同配置同日多连接对结果并存或并行执行。

新批次API请求必须携带originDatabaseId/destinationDatabaseId，老调用方需同步升级。原21参数协议、NULL键HASH修复、Axon导入七天清理、配置永久编号、样本/全量差异策略不变。

## 验证范围

本地后端及Spark验证使用Java17、H2和既有local-servlet-tests/JDBC6.0.0覆盖；不代表真实BES/Gauss/GDB运行时或两亿行压测。交付源码保留原生产profile与依赖，生产启动和所选库SQL兼容性按上述现场验收。
