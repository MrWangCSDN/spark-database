# BD 核对配置 SQL 校验实施计划

**目标**　手工保存时同步两侧查询的字段规则，校验完整业务键，拦截无效查询。

**依据**　Obsidian `01 Engineering/bd/数据库比对管理台` 的系统设计、数据模型和 API 接口三页。使用当前工作树、Java 17、JSQLParser 4.9、JDBC、React 和 TanStack Query。无新增依赖或 DDL，保留导入、复制、样本上限和 Spark 作业协议。

## 重点回归

- Axon 包装查询和日期占位符进入 BD 后可继续保存与导出。
- 联合索引少一列、普通索引、表达式或辅助表同名列不能充当键。
- 两侧列顺序不同，位置和字段设置仍正确，缺列和重复列必须拦截。
- 目标库报错、连接变化和任务占用不覆盖原有配置，不泄露凭据。
- 更换 SQL 或连接后不能继续使用上一次的选择，物理回查要使用最终键。

## 后端校验和保存

- [x] 在 `compare-service/src/test/java/cn/sunline/tss/compare/configuration/ConfigurationSqlApiTest.java` 用两个独立 H2 库验证预览、直接保存、键选择、错误、回滚和重新校验。先执行 `mvn -pl compare-service -Dtest=ConfigurationSqlApiTest test` 确认现有接口不能满足断言。
- [x] 在同名主包增加 `ConfigurationSqlAnalysis` 与 SQL 解析、JDBC 元数据读取代码。使用 `ConfigurationCommand` 的两侧 SQL 和旧字段，输出有序字段与 `keyOptions`。复用已保存的连接，核对当前 schema 以及完整唯一键。
- [x] 在 `ConfigurationRepository`、`ConfigurationService`、`ConfigurationController` 加入 `POST /api/configurations/analyze-sql` 和创建、修改必经校验。校验失败不写库。用真实连接调整旧保存测试夹具，执行全部配置用例。

## 页面与联调

- [x] 在 `compare-ui/src/pages/ConfigurationEditorPage.test.tsx` 验证空规则、单组自动勾选、多组选键再保存、错误和重新解析。先执行 `npm test -- --run ConfigurationEditorPage` 确认新用例失败。
- [x] 调整 `src/api/{types,client}.ts`、`src/pages/ConfigurationEditorPage.tsx`、`src/components/FieldRulesEditor.tsx`，支持解析预览与直接保存。解析结果更新字段和回查映射，手选整组业务键后提交。执行浏览器回归。
- [x] 验证 `npm test -- --run`、`npm run build`、`npm run e2e`、服务与 Spark 回归、可用本地数据库和 `git diff --check`，核对设计与实现，保留内网验收注意事项。
