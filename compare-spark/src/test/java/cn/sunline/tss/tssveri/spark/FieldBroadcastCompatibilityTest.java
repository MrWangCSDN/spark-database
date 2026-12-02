package cn.sunline.tss.tssveri.spark;

import org.apache.spark.SparkConf;
import org.apache.spark.SparkEnv;
import org.apache.spark.api.java.JavaSparkContext;
import org.apache.spark.broadcast.Broadcast;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.RowFactory;
import org.apache.spark.sql.catalyst.expressions.GenericRowWithSchema;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.StructType;
import org.apache.spark.storage.BroadcastBlockId;
import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class FieldBroadcastCompatibilityTest {
    @Test void readsResolvedFieldsAndSideSpecificValuesAfterBroadcastCacheEviction() throws Exception {
        SparkConf conf=new SparkConf().setAppName("field-broadcast-compatibility").setMaster("local[2]")
            .set("spark.serializer","org.apache.spark.serializer.KryoSerializer")
            .set("spark.ui.enabled","false").set("spark.driver.host","127.0.0.1")
            .set("spark.driver.bindAddress","127.0.0.1");
        try(var spark=new JavaSparkContext(conf);
            var connection=DriverManager.getConnection("jdbc:h2:mem:"+UUID.randomUUID(),"sa","")) {
            var definitions=List.of(field("id","编号","1"),field("amount","金额","0"),field("tenant","租户","0"));
            for(int count=1;count<=3;count++) {
                List<Row> configured=definitions.subList(0,count);
                var origin=QueryFieldResolver.resolve(connection,
                    "(SELECT 100 AS ignored,12 AS amount,'key' AS id,'tenant-a' AS tenant) q",
                    configured,SparkHandlerTable.FIELD_OLD_INDEX,"源",true);
                var resolved=QueryFieldResolver.resolve(connection,
                    "(SELECT 'tenant-a' AS tenant,'key' AS id,99 AS ignored,12 AS amount) q",
                    origin,SparkHandlerTable.FIELD_NEW_INDEX,"目标",true);
                var before=new ArrayList<>(resolved);
                var broadcast=SparkHandlerTable.broadcastFields(spark,resolved);
                try {
                    evictBroadcastValue(broadcast);
                    var oldRows=assertDoesNotThrow(()->SparkHandlerTable.RddToPair(SparkHandlerTable.FIELD_OLD_INDEX,
                        spark.parallelize(List.of(RowFactory.create(100,12,"key","tenant-a")),1),broadcast).collect());
                    assertEquals(1,oldRows.size());
                    assertEquals("[\"key\"]",oldRows.get(0)._1());
                    String[] expectedValues=switch(count) {
                        case 1 -> new String[]{"key"};
                        case 2 -> new String[]{"key","12"};
                        default -> new String[]{"key","12","tenant-a"};
                    };
                    assertArrayEquals(expectedValues,oldRows.get(0)._2().values);

                    evictBroadcastValue(broadcast);
                    var newRows=SparkHandlerTable.RddToPair(SparkHandlerTable.FIELD_NEW_INDEX,
                        spark.parallelize(List.of(RowFactory.create("tenant-a","key",99,12)),1),broadcast).collect();
                    assertEquals(1,newRows.size());
                    assertEquals("[\"key\"]",newRows.get(0)._1());
                    assertArrayEquals(expectedValues,newRows.get(0)._2().values);

                    evictBroadcastValue(broadcast);
                    String metadata=spark.parallelize(List.of(1),1).map(ignored->broadcast.value().stream()
                        .map(row->row.getAs("FIELD_NAME")+"|"+row.getAs("FIELD_MEMO")+"|"
                            +row.getAs("FIELD_OLD_INDEX")+"|"+row.getAs("FIELD_NEW_INDEX"))
                        .collect(Collectors.joining(","))).first();
                    String expectedMetadata=switch(count) {
                        case 1 -> "id|编号|3|2";
                        case 2 -> "id|编号|3|2,amount|金额|2|4";
                        default -> "id|编号|3|2,amount|金额|2|4,tenant|租户|4|1";
                    };
                    assertEquals(expectedMetadata,metadata);
                } finally {
                    broadcast.destroy();
                }
                assertEquals(before,resolved);
                assertThrows(UnsupportedOperationException.class,()->resolved.add(resolved.get(0)));
                for(Row field:configured) {
                    assertEquals(99,((Number)field.getAs("FIELD_OLD_INDEX")).intValue());
                    assertEquals(99,((Number)field.getAs("FIELD_NEW_INDEX")).intValue());
                }
            }
        }
    }

    private static Row field(String name,String memo,String key) {
        StructType schema=new StructType().add("FIELD_NAME",DataTypes.StringType)
            .add("FIELD_MEMO",DataTypes.StringType).add("FIELD_TYPE",DataTypes.StringType)
            .add("FIELD_OLD_INDEX",DataTypes.IntegerType).add("FIELD_NEW_INDEX",DataTypes.IntegerType)
            .add("FIELD_INDEX_FLAG",DataTypes.StringType);
        return new GenericRowWithSchema(new Object[]{name,memo,"1",99,99,key},schema);
    }

    private static void evictBroadcastValue(Broadcast<?> broadcast) {
        // local mode shares the driver's cached value; evict it to exercise an executor's Kryo read.
        var id=new BroadcastBlockId(broadcast.id(),"");
        SparkEnv.get().broadcastManager().cachedValues().remove(id);
        SparkEnv.get().blockManager().removeBlock(id,true);
    }
}
