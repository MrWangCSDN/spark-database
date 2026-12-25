package cn.sunline.tss.compare.filter;

import java.util.Arrays;
import java.util.List;
import cn.sunline.tss.compare.api.ApiException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.*;

class FilterExpressionTest {
    final List<FilterExpression.Field> fields = List.of(new FilterExpression.Field("Amount","2"),new FilterExpression.Field("memo","1"));
    final FilterExpression.Row row = new FilterExpression.Row(
        Arrays.asList("9007199254740993.01"," a'b "),Arrays.asList("9007199254740992.91",null),4);

    @ParameterizedTest
    @ValueSource(strings={"ABS(a.amount-b.Amount)<=0.1","a.amount = 9007199254740993.01",
        "origin_exists AND destination_exists AND difference_type IN (2,4)",
        "UPPER(TRIM(a.memo)) = 'A''B' AND CHAR_LENGTH(LOWER(a.memo))=5",
        "b.memo IS NULL AND NOT (difference_type BETWEEN 1 AND 3)",
        "CASE WHEN b.memo IS NULL THEN 1 ELSE 1/0 END = 1",
        "CASE difference_type WHEN 4 THEN 1 ELSE 1/3 END=1",
        "COALESCE(NULL, 1, 1/0)=1 AND NULLIF(a.amount,a.amount) IS NULL",
        "CAST('1.245' AS DECIMAL(4,2))=1.25 AND ROUND(-1.245,2)=-1.25",
        "CAST(a.amount AS VARCHAR)='9007199254740993.01'","(b.memo='x' OR 1=1) AND 1/8=0.125",
        "9999999999999999999999999999999 + 1 = 10000000000000000000000000000000"})
    void exactAndLazy(String sql){assertThat(FilterExpression.compile(sql,fields).matches(row)).isTrue();}

    @Test void loanCodeMatchesOnlyTheNinthCharacter() {
        var names = List.of(new FilterExpression.Field("LOAN_DUEBILL_CD", "1"));
        var condition = FilterExpression.compile("substring(a.loan_duebill_cd ,9,1)='t'", names);
        assertThat(condition.referencedFields()).containsExactly("LOAN_DUEBILL_CD");
        assertThat(condition.matches(new FilterExpression.Row(List.of("12345678t0"), null, 3))).isTrue();
        for (String code : List.of("1234567t0t", "12345678", "", "12345678T")) {
            assertThat(condition.matches(new FilterExpression.Row(List.of(code), null, 3))).isFalse();
        }
        assertThat(condition.matches(new FilterExpression.Row(null, List.of("12345678t"), 2))).isFalse();
    }

    @ParameterizedTest @ValueSource(strings={
        "SuBsTr(a.memo, 2, 1) = '😀'", "SUBSTRING(a.memo, 3) = '中文'",
        "substr(a.memo, -2, 2147483647) = '中文'", "substr(a.memo,-4,1) = 'A'",
        "substring(b.memo,LENGTH(b.memo)-1) = 'xy'", "substr(a.memo,-5) = ''",
        "substr(a.memo,0,1) = ''", "substr(a.memo,1,0) = ''", "substr(a.memo,1,-1) = ''",
        "substr(a.memo,2147483647,1) = ''", "substr(a.memo,-2147483648) = ''",
        "substr(a.memo,NULL) IS NULL", "substr(a.memo,1,NULL) IS NULL", "substr(NULL,1,2) IS NULL"})
    void substringsUseCodePointsAndRespectBounds(String sql) {
        var values = new FilterExpression.Row(List.of("1","A😀中文"), List.of("2","xy"), 4);
        assertThat(FilterExpression.compile(sql, fields).matches(values)).isTrue();
    }

    @ParameterizedTest @ValueSource(strings={"NOT (b.memo='x')","1 NOT IN (2,NULL)","2 BETWEEN NULL AND 3","NULL = NULL","b.memo='x' OR 1=2",
        "NOT (SUBSTRING(b.memo, 9, 1) = 't')"})
    void unknownNeverMatches(String sql){assertThat(FilterExpression.compile(sql,fields).matches(row)).isFalse();}

    @ParameterizedTest @ValueSource(strings={"1/3=0","1/0=1","CAST(a.memo AS DECIMAL)=0","CAST(123 AS DECIMAL(2,0))=1","CAST('1e99999' AS DECIMAL)>0",
        "substr(a.memo,1.5)='x'", "substring(a.memo,1,2147483648)='x'"})
    void executionErrorsHaveFixedCode(String sql){
        var expression=FilterExpression.compile(sql,fields);
        assertThatThrownBy(()->expression.matches(row)).isInstanceOfSatisfying(ApiException.class,e->assertThat(e.code()).isEqualTo("FILTER_EVALUATION_FAILED"));
    }

    @ParameterizedTest @ValueSource(strings={"a.missing=1","amount=1","c.amount=1","a.memo>1","a.memo+1=2","a.amount","ABS(a.memo)=0",
        "substr(a.memo)='a'", "substring(a.memo,1,2,3)='a'", "substr(a.amount,1)='1'",
        "substring(a.memo,'1',1)='a'", "substr(a.memo,1,true)='a'", "schema.substr(a.memo,1)='a'",
        "substring(DISTINCT a.memo,1,1)='a'", "substr(a.memo,(SELECT 1))='a'",
        "1 IN (SELECT 1)","EXISTS (SELECT 1)","random()>0","schema.abs(1)=1","sum(a.amount)>0",
        "ABS(DISTINCT a.amount)>0","1=1; SELECT 1","a.amount=1 trailing","CAST(1 AS CHAR(0))='x'",
        "CAST(1 AS DECIMAL(5000,0))=1","CASE WHEN 1=2 THEN a.memo ELSE 1 END = 1"})
    void rejectsUnsupportedSqlDuringValidation(String sql){
        assertThatThrownBy(()->FilterExpression.compile(sql,fields)).isInstanceOf(ApiException.class);
    }

    @Test void absentSideIsDifferentFromPresentNull(){
        var condition=FilterExpression.compile("NOT destination_exists AND b.memo IS NULL AND origin_exists",fields);
        assertThat(condition.matches(new FilterExpression.Row(Arrays.asList("3",null),null,2))).isTrue();
        assertThat(condition.matches(row)).isFalse();
    }
    @Test void validationReturnsCanonicalReferencedFieldsAndRejectsAmbiguity(){
        assertThat(FilterExpression.compile("a.amount=b.AMOUNT AND a.memo IS NULL",fields).referencedFields()).containsExactly("Amount","memo");
        assertThatThrownBy(()->FilterExpression.compile("a.amount=0",List.of(fields.get(0),fields.get(0)))).isInstanceOf(ApiException.class);
    }

    @Test void missingFieldDiagnosticsUseParsedColumnsAndNeverIncludeLiteralValues() {
        assertThatThrownBy(()->FilterExpression.compile(
            "COALESCE(a.\"OldMemo\",b.oldmemo)='a.privateValue' AND origin_exists AND b.amount>0",fields))
            .isInstanceOf(ApiException.class).hasMessageContaining("a.OldMemo").hasMessageContaining("b.oldmemo")
            .hasMessageNotContaining("privateValue").hasMessageNotContaining("origin_exists").hasMessageNotContaining("amount");
    }
    @Test void quotedIdentifiersUseConfiguredNamesIncludingEscapedQuotesAndParentheses(){
        var names=List.of(new FilterExpression.Field("gross amount","2"),new FilterExpression.Field("he\"s('","1"));
        var expression=FilterExpression.compile("a.\"gross amount\">0 AND b.\"he\"\"s('\"='ok'",names);
        assertThat(expression.referencedFields()).containsExactly("gross amount","he\"s('");
        assertThat(expression.matches(new FilterExpression.Row(List.of("1",""),List.of("0","ok"),4))).isTrue();
    }

    @ParameterizedTest @ValueSource(ints={8192,8193,65536})
    void acceptsLongConditionsWithoutTruncatingTheirTail(int length) {
        String sql="a.memo='😀" + "中".repeat(length-"a.memo='😀' OR difference_type=4".length()) + "' OR difference_type=4";
        assertThat(sql).hasSize(length);
        assertThat(FilterExpression.compile(sql,fields).matches(row)).isTrue();
        assertThatThrownBy(()->FilterExpression.compile(sql+"; SELECT 1",fields)).isInstanceOf(ApiException.class);
    }

    @Test void longInListMatchesTheLastLoanCodeOnlyWhenPresent() {
        var names=List.of(new FilterExpression.Field("loan_duebill_cd","1"));
        var codes=new java.util.StringJoiner(",","a.loan_duebill_cd IN (",")");
        for (int i=0;i<900;i++) codes.add("'LOAN-20261225-"+i+"'");
        assertThat(codes.length()).isGreaterThan(8192);
        var condition=FilterExpression.compile(codes.toString(),names);
        assertThat(condition.matches(new FilterExpression.Row(List.of("LOAN-20261225-899"),null,3))).isTrue();
        assertThat(condition.matches(new FilterExpression.Row(List.of("LOAN-20261225-900"),null,3))).isFalse();
    }

    @Test void distinguishesLengthDepthAndNodeLimits(){
        assertThatThrownBy(()->FilterExpression.compile(" ".repeat(65534)+"1=1",fields))
            .isInstanceOf(ApiException.class).hasMessageContaining("65536");
        assertThatThrownBy(()->FilterExpression.compile("(".repeat(70)+"1=1"+")".repeat(70),fields))
            .isInstanceOf(ApiException.class).hasMessageContaining("64");
        assertThatThrownBy(()->FilterExpression.compile("1 IN ("+"1,".repeat(1024)+"1)",fields))
            .isInstanceOf(ApiException.class).hasMessageContaining("1024");
    }
}
