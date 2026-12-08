# 差异样本主键与数据库记录回查升级

本版在每日结果差异样本的每一行增加DB查询。核对主键显示字段名及对应值；“主键相同、字段不同”查两侧，“仅某库存在”只查并展示有数据的那一侧。

每日结果和全量归档的样本列表按各侧核对时的字段类型展示金额。比如 `NUMERIC(24,2)` 的 `0.00 → 1.00` 显示为 `0 → 1`，鼠标悬停可查看样本原值。真实的小数位、文本编号和核对键保留；缺少类型快照的旧样本按原值显示。对于已有快照的样本，更新 BD 服务后直接刷新页面即可。

每次打开弹窗都按该条样本的完整主键查当前记录。默认显示主键和本条差异字段，单侧存在时显示该侧配置的核对字段。需要更多字段时可选以下一种。

| 页面选项 | 展示的字段 |
|---|---|
| 核对 SQL 全部字段 | 显示本次核对 SQL 输出的每一列，包括值相同的普通列、关联列和计算列。列名和顺序沿用该侧 SQL 的结果集，金额等计算列显示表达式的结果。 |
| 主表全部物理字段 | 按配置的主键或唯一索引键查询当前业务主表。显示主表的列名、列序和原始值，包括核对 SQL 没选的列。单个金额列经过 `CAST`、`ROUND` 或 `TRUNC` 后参与核对时，对应的真实列可标记核对差异。 |

两个选项互斥，取消勾选恢复默认。“核对 SQL 全部字段”保留原 SQL 的关联和过滤条件，无需填写物理表映射。升级已有回查功能的环境时，只需更新带内嵌前端的 BD 服务。仍在保留期内且有完整查询快照的结果可以直接使用该选项。

“DB 查询”弹窗占据接近整个浏览器窗口。每个数据库独立选择展示方式：只查到一条记录时，按字段顺序纵向显示字段名、类型和值；查到多条或提示还有更多记录时，每条记录占一行。桌面并排展示两库，窄屏上下排列。可以展开、复制只读 SQL，查看查询时间和每侧状态。查到的是数据库当前记录，业务数据变化后可能与核对时的差异样本不同。

## 存量库升级

1. 在独立目录使用JDK17及现场BES/openGauss制品库构建。源码ZIP已经内置前端，内网无需Node/npm：

   ```bash
   bash bin/package.sh -Pspark-3.4 -Dskip.installnodenpm=true -Dskip.npm=true clean
   ```

2. 构建成功后停止新增任务，等待在途Spark结束，停止BD；备份服务/Spark JAR、现场配置与元数据库。
3. 连接服务与Spark共用的元数据库/schema，检查以下列，未添加时只执行对应的一份增量：

   - GaussDB/PostgreSQL：`sql/add_bcomp_record_query_context_new.sql`
   - GDB/MySQL：`sql/add_bcomp_record_query_context_gdb.sql`

   新增`TSS_BCOMP_RESULT_NEW.QUERY_CONTEXT_JSON`和`TSS_BCOMP_TABLE_SQL_NEW.RECORD_QUERY_CONFIG`两个可空文本列。已执行过不得重复执行；GDB DDL隐式提交，部分执行过只补缺列。不要清历史或重跑完整建表脚本。更早版本升级还须按实际结构补齐既有迁移。

4. 同时更新服务JAR、实际`app_resource`指向的Spark JAR和随服务内置的前端，保留现场`config/bd.env`、密码、Jasypt口令、驱动和Spark路径。
5. 按原流程启动，浏览器强制刷新。用小配置重新比对后验收主键、SQL及DB查询。

服务新增SQL解析依赖`com.github.jsqlparser:jsqlparser:4.9`，源码ZIP的`offline-maven/`附官方JAR、原始POM及校验值。按其中README安装到现场Maven本地仓库，或将相同坐标导入内网制品库后再构建。其余既有依赖沿用现场原制品库。

本次没有新增必填配置参数。新建空库的最新`create_bcomp_new.sql`和`create_bcomp_gdb.sql`已包含两列。

结构检查（GDB/MySQL用`database()`代替`current_schema()`）：

```sql
SELECT table_name, column_name, data_type
FROM information_schema.columns
WHERE table_schema = current_schema()
  AND ((LOWER(table_name) = 'tss_bcomp_result_new' AND LOWER(column_name) = 'query_context_json')
    OR (LOWER(table_name) = 'tss_bcomp_table_sql_new' AND LOWER(column_name) = 'record_query_config'))
ORDER BY table_name;
```

## 主表和主键映射

查询会按冻结的 SQL 逐层解析别名。即使 Axon 在原 SQL 外增加了 `result_q` 投影，只要各层直接引用同一物理表的全部核对主键，就可以查询该表的所有物理字段。GaussDB/PostgreSQL 的表名未写 schema 时，回查使用该侧业务连接的 `search_path` 定位可见表。已有完整快照且仍在保留期内的样本，更新 BD 服务后可直接打开。

主表与其他物理表做 INNER JOIN 或 LEFT JOIN 时，建议在 SQL 中用主表别名明确写出每个核对键，例如 `a.account_no, a.sub_no`。物理模式高亮能追溯到主表的核对差异列。要查看关联表返回的字段，可选“核对 SQL 全部字段”。对于自关联、计算后的键或字段归属不明确的查询，如需读取主表原始列，在“核对配置 → 编辑 → 记录回查物理表映射”分别填写两侧的主表和每个核对键的物理列。

例如配置核对主键为`ACCOUNT_ID`、`SUB_ID`，物理列为`account_no`、`sub_no`：

```json
{
  "origin": {
    "table": "business.account",
    "keys": {"ACCOUNT_ID": "account_no", "SUB_ID": "sub_no"}
  },
  "destination": {
    "table": "business.account",
    "keys": {"ACCOUNT_ID": "account_no", "SUB_ID": "sub_no"}
  }
}
```

映射必须覆盖完整复合主键。设置保存后重新执行核对，结果会冻结本次映射。Axon旧格式导入不携带这项可选映射，重新导入后需要重新维护或使用自动识别。映射不改原核对SQL和字段比较规则。

## 历史与查询边界

旧结果没有执行SQL/字段定义/原始键快照，在保留期内仍能查看原差异数据，但不能可靠回查。页面会明确提示重新核对，不拿当前配置冒充历史SQL。普通样本、全量与共享存档统一按服务时区的发布时间保留今天及前六个自然日；到期后立即拒绝差异行读取和 DB 回查，无需等待后台物理清理。同日期被新成功结果替换后，旧样本查询也会拒绝。升级及旧配置兼容见[统一七自然日保留说明](seven-natural-day-retention.md)。

新结果保存各侧原始键值，NULL用`IS NULL`，保留文本空白和数值类型。NULL/空键可能对应多行，最多返回100行并提示是否还有记录。大文本/二进制值在数据库返回前裁剪，弹框保留全部列名与原类型并明确标记值截断；普通样本过期后仍可展开复制已保留的执行SQL，执行统计也保留。页面关闭已打开或在途的回查、隐藏旧业务行和分页；服务在回查前及返回业务值前均检查是否到期。单侧返回有界数据；超时、字段过多或不支持的键类型明确提示，不取消过滤降级查询。不能建立服务端只读事务的数据库连接拒绝回查。

后续修改连接URL、用户名或驱动会使旧结果回查提示连接已变化；只轮换密码可以继续查询。后续修改SQL或字段配置不会改写已有结果SQL快照。

## 验收

- 复合主键每个字段名和值正确对应，包括NULL、带空格文本和数值键。
- 三个差异类别都有逐行DB查询按钮；单侧类别不连接另一侧。
- 勾选“核对 SQL 全部字段”，核实普通列、SQL 别名、计算金额和关联列均按原结果集顺序展示，核对差异有高亮，且只返回当前主键命中的记录。
- 切换到“主表全部物理字段”后，可见原 SQL 省略的主表列。核实两侧原始主键的值、差异列和关联表同名列的归属。
- SQL展开/复制在内网HTTP页面可用，结果及SQL不可编辑。
- 一侧查询失败时保留另一侧成功网格；旧版本、样本已清理和端点变化有明确提示。
