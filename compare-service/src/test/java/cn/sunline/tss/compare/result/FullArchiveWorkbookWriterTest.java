package cn.sunline.tss.compare.result;

import cn.sunline.tss.compare.result.FullArchiveRepository.RuleRow;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class FullArchiveWorkbookWriterTest {
    @Test void conditionsThatFitKeepTheExistingColumns() throws Exception {
        String boundary="a.memo='"+"字".repeat(32758)+"'";
        try(var book=export(new RuleRow("单格",boundary,"ROW",2,3,null))) {
            var sheet=book.getSheet("规则命中");
            assertThat((Iterable<Cell>)sheet.getRow(0)).extracting(Cell::getStringCellValue)
                .containsExactly("规则名称","条件","动作","规则版本","命中记录","执行状态","失效原因");
            assertThat(sheet.getRow(1).getCell(1).getStringCellValue()).hasSize(32767).isEqualTo(boundary);
            assertThat(sheet.getRow(1).getCell(4).getNumericCellValue()).isEqualTo(3);
        }
    }

    @Test void severalSingleCellConditionsCanShareAnExport() throws Exception {
        String first="a.memo='"+"甲".repeat(22000)+"'";
        String second="a.memo='"+"乙".repeat(22000)+"'";
        try(var book=export(new RuleRow("A",first,"ROW",1,0,null),new RuleRow("B",second,"ROW",1,0,null))) {
            var sheet=book.getSheet("规则命中");
            assertThat(sheet.getRow(0).getLastCellNum()).isEqualTo((short)7);
            assertThat(sheet.getRow(1).getCell(1).getStringCellValue()).isEqualTo(first);
            assertThat(sheet.getRow(2).getCell(1).getStringCellValue()).isEqualTo(second);
        }
    }

    @Test void longConditionsFollowAllReasonColumnsWithoutSplittingSurrogatePairs() throws Exception {
        var codes=new StringBuilder();
        for(int i=0;codes.length()<65536;i++) codes.append("单据").append(i).append(',');
        String sql="a.memo='"+codes.substring(0,32758)+"𠮷"+codes.substring(32758,65522)+"𠮷尾'";
        String reason="列".repeat(32766)+"𠮷、missing 不存在";
        assertThat(sql).hasSize(65536);
        try(var book=export(new RuleRow("命中",sql,"ROW",2,1,null),
                            new RuleRow("失效",sql,"FIELD",3,0,reason),
                            new RuleRow("旧规则","a.amount>1","ROW",1,0,null))) {
            var sheet=book.getSheet("规则命中");
            assertThat(sheet.getPhysicalNumberOfRows()).isEqualTo(4);
            assertThat((Iterable<Cell>)sheet.getRow(0)).extracting(Cell::getStringCellValue)
                .containsExactly("规则名称","条件","动作","规则版本","命中记录","执行状态","失效原因",
                    "失效原因（续 1）","条件（续 1）","条件（续 2）");
            for(int i:List.of(1,2)) {
                var row=sheet.getRow(i);
                assertThat(row.getCell(1).toString()+row.getCell(8)+row.getCell(9)).isEqualTo(sql);
                assertThat(row.getCell(8).getStringCellValue()).startsWith("𠮷");
                assertThat(row.getCell(9).getStringCellValue()).isEqualTo("𠮷尾'");
            }
            var invalid=sheet.getRow(2);
            assertThat(invalid.getCell(5).toString()).isEqualTo("规则失效");
            assertThat(invalid.getCell(6).toString()+invalid.getCell(7)).isEqualTo(reason);
            assertThat(sheet.getRow(3).getCell(1).toString()).isEqualTo("a.amount>1");
            assertThat(sheet.getRow(3).getCell(8)).isNull();
        }
    }

    @Test void repetitiveLongConditionOpensWithDefaultWorkbookReaderSettings() throws Exception {
        String sql="a.memo='"+"账".repeat(65527)+"'";
        byte[] template=write(new RuleRow("长条件",sql,"ROW",1,0,null));
        try(var book=new XSSFWorkbook(new ByteArrayInputStream(template))) {
            var row=book.getSheet("规则命中").getRow(1);
            assertThat(row.getCell(1).toString()+row.getCell(7)+row.getCell(8)).isEqualTo(sql);
        }
        var detail=JsonNodeFactory.instance.objectNode().put("duplicateSide","origin");
        detail.putArray("keys").addObject().put("name","id").put("value","K1");
        var appended=DuplicateKeyWorkbook.append(template,rows->
            rows.member(summary,new DailyResultRepository.Sample("K1",detail,1)));
        try(var input=appended.getInputStream();var book=new XSSFWorkbook(input)) {
            var row=book.getSheet("规则命中").getRow(1);
            assertThat(row.getCell(1).toString()+row.getCell(7)+row.getCell(8)).isEqualTo(sql);
            assertThat(book.getSheet("比对键重复").getRow(1).getCell(12).toString()).isEqualTo("K1");
        }
    }

    private XSSFWorkbook export(RuleRow... rules) throws Exception {
        return new XSSFWorkbook(new ByteArrayInputStream(write(rules)));
    }

    private final DailyResultSummary summary=new DailyResultSummary(1,"20261225","run","20261225","batch","D","配置","领域",
        1L,"源",2L,"目标",1,1,0,0,0,1,-1,0,0,1,"20261225120000","0");

    private byte[] write(RuleRow... rules) {
        var data=new FullArchiveRepository.ExportSnapshot(summary,"filter",JsonNodeFactory.instance.objectNode(),
            Map.of(),List.of(rules),true);
        return new FullArchiveWorkbookWriter().write(data);
    }
}
