# 差异规则字符串截取 Implementation Plan

> **For agentic workers:** Use superpowers:executing-plans for the single task below.

**Goal:** 让原侧编号第 9 位为 t 的条件能校验、保存并过滤已有归档。
**Architecture:** 在 FilterExpression 复用已解析的参数和类型校验；页面展示同一写法。
**Tech Stack:** Java 17、JSqlParser 4.9、JUnit 5、React。
**Spec:** Obsidian 01 Engineering/bd/全量差异存档与规则过滤-系统设计.md。

## Global Constraints

保留原值、SQL 三值逻辑和错码；不执行用户 SQL，不改变存储。

## Review Focus

第九位及相邻误匹配、Unicode 补充字符、空侧与 NULL、越界与整数溢出、禁用语法。

### Task 1: 规则校验与全量过滤

- [x] 在 compare-service/src/test/java/cn/sunline/tss/compare/filter/ 的 FilterExpressionTest 加入 `substring(a.loan_duebill_cd,9,1)='t'` 和边界用例；RuleApiTest 通过校验和保存后，用超过页面预览长度的存档字段验证只排除一行。
- [x] 使用 `mvn -pl compare-service -Plocal-servlet-tests -Dgauss-jdbc.version=6.0.0 -Dskip.installnodenpm=true -Dskip.npm=true -Dtest=FilterExpressionTest,RuleApiTest test` 验证原实现拒绝新规则。
- [x] 在 compare-service/src/main/java/cn/sunline/tss/compare/filter/FilterExpression.java 的 function 分派中支持两种名称、两或三个参数，以码点定位，精确取整数；在 compare-ui/src/pages/DifferenceRuleEditorPage.tsx 和 docs/migration/full-archive-rules.md 中补充示例。
- [x] 用项目指定 Node 22.14 运行管理台测试并构建，再使用同样的 Maven 参数去掉 -Dtest 运行 compare-service verify；检查测试无失败且服务包内有新页面。
