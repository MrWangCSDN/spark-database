package cn.sunline.tss.tssveri.spark;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.types.*;
import org.apache.spark.sql.catalyst.expressions.GenericRowWithSchema;
import scala.Tuple2;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ComparisonSummaryTest {
    @ParameterizedTest @ValueSource(ints={201,700})
    void preservesFullDifferentFieldListUntilItsSeparateQueryBudgetIsExceeded(int count) throws Exception {
        List<Row> fields=new ArrayList<>();
        List<String> names=new ArrayList<>();
        String[] origin=new String[count],destination=new String[count];
        for(int i=0;i<count;i++) {
            String name="field_"+i+"x".repeat(90);
            names.add(name);
            fields.add(field(name,"1",null));
            origin[i]="a";
            destination[i]="b";
        }
        var groups=List.of(group("key",Collections.singletonList(origin),Collections.singletonList(destination)));
        var result=SparkHandlerTable.comparePartition(groups.iterator(),fields,Map.of(),new HashMap<>(),1);
        var mapper=new ObjectMapper();
        var detail=mapper.readTree(result.samples("4").get(0).json());
        assertTrue(detail.path("truncated").asBoolean());
        assertTrue(detail.path("fields").size()<count);
        var available=count==201;
        assertEquals(mapper.valueToTree(available),detail.path("queryFieldsAvailable"));
        assertEquals(mapper.valueToTree(available?names:null),detail.path("queryFields"));
    }

    private static Row field(String name,String type,String ignore) {
        StructType schema=new StructType().add("FIELD_NAME",DataTypes.StringType).add("FIELD_MEMO",DataTypes.StringType).add("FIELD_TYPE",DataTypes.StringType).add("FIELD_IGNORE_FLAG",DataTypes.StringType).add("FIELD_IGNORE_VALUE",DataTypes.StringType).add("FIELD_ENUM_INDEX",DataTypes.IntegerType).add("FIELD_INDEX_FLAG",DataTypes.StringType);
        return new GenericRowWithSchema(new Object[]{name,name+"中文",type,"0",ignore,null,"0"},schema);
    }
    private static Tuple2<String,Tuple2<Iterable<CountedRow>,Iterable<CountedRow>>> group(String key,List<String[]> a,List<String[]> b) {
        List<CountedRow> origin=a.stream().map(values->new CountedRow(key,values,false)).toList();
        List<CountedRow> destination=b.stream().map(values->new CountedRow(key,values,false)).toList();
        return new Tuple2<>(key,new Tuple2<>(origin,destination));
    }
    @Test void countsDifferentRowOnceAndKeepsAllDifferentFieldsWithoutDoubleRounding() {
        var groups=List.of(group("key",Collections.singletonList(new String[]{"9007199254740992","a"}),Collections.singletonList(new String[]{"9007199254740993","b"})));
        var result=SparkHandlerTable.comparePartition(groups.iterator(),List.of(field("amount","2",null),field("name","1",null)),Map.of(),new HashMap<>(),1000);
        assertEquals(1,result.different);assertEquals(2,result.samples("4").get(0).fields.size());
        assertEquals("amount中文",result.samples("4").get(0).fields.get(0).label);
    }
    @Test void anIgnoredFieldCannotEraseAnotherFieldsDifference() {
        var groups=List.of(group("key",Collections.singletonList(new String[]{"a","IGNORE"}),Collections.singletonList(new String[]{"b","other"})));
        var result=SparkHandlerTable.comparePartition(groups.iterator(),List.of(field("name","1",null),field("ignored","1","7")),Map.of(7,Set.of("IGNORE")),new HashMap<>(),1000);
        assertEquals(1,result.different);assertEquals(1,result.samples("4").get(0).fields.size());
        assertEquals("name",result.samples("4").get(0).fields.get(0).name);
    }
    @Test void rejectsMalformedRoutingThatSendsTwoUnclassifiedMembersIntoOneGroup() {
        var groups=List.of(group("key",List.of(new String[]{"a"},new String[]{"b"}),Collections.singletonList(new String[]{"c"})));
        assertThrows(IllegalArgumentException.class,()->SparkHandlerTable.comparePartition(groups.iterator(),List.of(field("name","1",null)),Map.of(),new HashMap<>(),1000));
    }
    @Test void countAndSamplePassesShareExactlyTheSameFieldComparison() {
        var fields=List.of(field("amount","2",null),field("name","1",null),field("ignored","1","7"));
        var groups=List.of(
            group("both",Collections.singletonList(new String[]{"1.00","old","IGNORE"}),Collections.singletonList(new String[]{"2","new","different"})),
            group("name",Collections.singletonList(new String[]{"1.00","before","IGNORE"}),Collections.singletonList(new String[]{"1","after","different"}))
        );
        var ignored=Map.of(7,Set.of("IGNORE"));
        var counts=SparkHandlerTable.countPatternsPartition(groups.iterator(),fields,ignored,new HashMap<>());
        var selection=counts.select(127,1000);
        var result=SparkHandlerTable.comparePartition(groups.iterator(),fields,ignored,new HashMap<>(),1000,selection.retainedIds(),selection.patternSampleLimit());
        var sampled=new TreeMap<String,Long>();
        result.patterns().forEach(pattern->sampled.put(pattern.id,pattern.count));
        assertEquals(counts.snapshot(),sampled);
        assertEquals(2,result.different);
    }
}
