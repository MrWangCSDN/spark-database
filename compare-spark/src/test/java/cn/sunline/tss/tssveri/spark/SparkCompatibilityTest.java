package cn.sunline.tss.tssveri.spark;

import org.junit.jupiter.api.Test;
import org.apache.spark.sql.SparkSession;
import org.apache.spark.scheduler.SparkListener;
import org.apache.spark.scheduler.SparkListenerJobStart;
import org.apache.spark.scheduler.SparkListenerStageSubmitted;
import scala.collection.JavaConverters;
import java.util.concurrent.CopyOnWriteArrayList;
import java.sql.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class SparkCompatibilityTest {
    @Test void rejectsIncompleteContractBeforeStartingSpark() {
        assertThrows(IllegalArgumentException.class, () -> SparkHandlerTable.main(new String[]{"job"}));
    }
    @Test void legacyRangeMarkerUsesHash() throws Exception {
        compareTables("RANGE", 2);
    }
    @Test void legacyNtileMarkerUsesHash() throws Exception {
        compareTables("NTILE", 2);
    }
    @Test void hashReadsWithoutPartitionFlagsAndUsesSideSpecificCompositeAliases() throws Exception {
        compareTables("HASH", 4);
    }
    @Test void hashOneUsesSingleRead() throws Exception {
        compareTables("HASH", 1);
    }
    @Test void explicitFullSavesEveryCategory() throws Exception { compareTables("HASH", 2, -1, 1); }
    @Test void explicitZeroOverridesGlobalThousandAndKeepsFullCounts() throws Exception {
        compareTables("HASH", 1, 0, 1000);
    }
    @Test void perTableCapOverridesSmallerGlobalCap() throws Exception {
        compareTables("HASH", 2, 2, 1);
    }
    private void compareTables(String strategy, int partitions) throws Exception {
        compareTables(strategy, partitions, null, 1);
    }
    private void compareTables(String strategy, int partitions, Integer tableLimit, int globalLimit) throws Exception {
        String url="jdbc:h2:mem:spark_"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1";
        try(var c=DriverManager.getConnection(url,"sa",""); var s=c.createStatement()) {
            org.h2.tools.RunScript.execute(c,java.nio.file.Files.newBufferedReader(java.nio.file.Path.of("../sql/create_bcomp_new.sql")));
            s.execute("insert into TSS_BCOMP_CONF_NEW(BCOMP_INDEX,BCOMP_NAME,BCOMP_PARTITION_NUM,BCOMP_SHARD_STRATEGY) values(1,'TEST',"+partitions+",'"+strategy+"')");
            if(tableLimit!=null) s.execute("update TSS_BCOMP_CONF_NEW set BCOMP_SAMPLE_LIMIT="+tableLimit+" where BCOMP_INDEX=1");
            s.execute("insert into TSS_BCOMP_DATABASE_CONFIG_NEW(DATABASE_ID,DATABASE_NAME) values(1,'sit'),(2,'uat')");
            s.execute("insert into TSS_BCOMP_TABLE_SQL_NEW(BCOMP_INDEX,ORIG_DATABASE_ID,DEST_DATABASE_ID) values(1,1,2)");
            s.execute("insert into TSS_BCOMP_FIELD_NEW(BCOMP_INDEX,FIELD_NAME,FIELD_TYPE,FIELD_OLD_INDEX,FIELD_NEW_INDEX,FIELD_INDEX_FLAG,FIELD_PARTITION_FLAG,FIELD_ENUM_INDEX,FIELD_IGNORE_VALUE,FIELD_IGNORE_FLAG) values(1,'ID','1',1,1,'1','1',null,null,'0'),(1,'VAL','1',2,2,'0','0',null,null,'0')");
            s.execute("insert into TSS_BCOMP_TASK_NEW(BCOMP_INDEX,TASK_BUSI_DATE,TASK_BATCH,BCOMP_TIME_NODE,TASK_STATE) values(1,'20260920','1','A','2')");
            s.execute("create table OLD_DATA(ID int,VAL varchar(100))");
            s.execute("create table NEW_DATA(ID int,VAL varchar(100))");
            s.execute("insert into OLD_DATA values(1,'same'),(2,'old'),(3,'missing-new'),(5,'a'),(6,'b'),(7,'only-origin')");
            s.execute("insert into NEW_DATA values(1,'same'),(2,'new'),(4,'missing-old'),(5,'a'),(6,'c'),(8,'only-dest')");
            int extraChanged=Integer.valueOf(-1).equals(tableLimit)?20001:0;
            if(extraChanged>0) {
                s.execute("INSERT INTO OLD_DATA SELECT X+10,'left' FROM SYSTEM_RANGE(1,"+extraChanged+")");
                s.execute("INSERT INTO NEW_DATA SELECT X+10,'right' FROM SYSTEM_RANGE(1,"+extraChanged+")");
            }
            if ("HASH".equals(strategy)) {
                s.execute("update TSS_BCOMP_FIELD_NEW set FIELD_PARTITION_FLAG='0'");
                s.execute("alter table OLD_DATA add TENANT varchar(30) default 'tenant|中文'");
                s.execute("alter table NEW_DATA add TENANT varchar(30) default 'tenant|中文'");
                s.execute("insert into TSS_BCOMP_FIELD_NEW(BCOMP_INDEX,FIELD_NAME,FIELD_TYPE,FIELD_OLD_INDEX,FIELD_NEW_INDEX,FIELD_INDEX_FLAG,FIELD_PARTITION_FLAG,FIELD_ENUM_INDEX,FIELD_IGNORE_VALUE,FIELD_IGNORE_FLAG) values(1,'TENANT','1',3,1,'1','0',null,null,'0')");
                s.execute("update TSS_BCOMP_FIELD_NEW set FIELD_NEW_INDEX=2 where FIELD_NAME='ID'");
                s.execute("update TSS_BCOMP_FIELD_NEW set FIELD_NEW_INDEX=3 where FIELD_NAME='VAL'");
            }
            // Different JDBC decimal scales must identify the same numeric primary key.
            s.execute("ALTER TABLE OLD_DATA ALTER COLUMN ID DECIMAL(20,0)");
            s.execute("ALTER TABLE NEW_DATA ALTER COLUMN ID DECIMAL(20,2)");
            s.execute("UPDATE TSS_BCOMP_FIELD_NEW SET FIELD_TYPE='2' WHERE FIELD_NAME='ID'");
            // 由原main创建SparkSession，保证原Kryo/内存配置也参与验证。
            var properties=Map.of("spark.master","local[2]", "spark.ui.enabled","false",
                "spark.driver.host","127.0.0.1", "spark.driver.bindAddress","127.0.0.1",
                "spark.compare.detailLimit",Integer.toString(globalLimit), "spark.default.parallelism","2", "spark.sql.shuffle.partitions","2",
                "spark.compare.fieldMatchByName","false");
            var previous=new HashMap<String,String>();
            properties.forEach((key,value) -> { previous.put(key,System.getProperty(key)); System.setProperty(key,value); });
            List<Integer> jdbcStagePartitions=new CopyOnWriteArrayList<>();
            previous.put("spark.extraListeners",System.getProperty("spark.extraListeners"));
            System.setProperty("spark.extraListeners",JdbcPartitionListener.class.getName());
            JdbcPartitionListener.partitions=jdbcStagePartitions;
            JdbcPartitionListener.jobs=0;
            try {
                SparkHandlerTable.main(new String[]{"compat",url,"sa","","org.h2.Driver","2","1","20260920","1","A",url,"sa","","org.h2.Driver",("HASH".equals(strategy) ? "(SELECT ID AS \"old id\",VAL,TENANT FROM OLD_DATA) old_src" : "OLD_DATA"),url,"sa","","org.h2.Driver",("HASH".equals(strategy) ? "(SELECT TENANT AS \"new tenant\",ID AS \"new id\",VAL FROM NEW_DATA) new_src" : "NEW_DATA"),"20260919"});
            } finally {
                if(SparkSession.getDefaultSession().isDefined()) SparkSession.getDefaultSession().get().stop();
                SparkSession.clearActiveSession(); SparkSession.clearDefaultSession();
                previous.forEach((key,value) -> { if(value==null) System.clearProperty(key); else System.setProperty(key,value); });
            }
            try(var r=s.executeQuery("select * from TSS_BCOMP_TASK_NEW")) {
                assertTrue(r.next()); assertEquals("3",r.getString("TASK_STATE")); assertEquals("1",r.getString("TASK_RESULT"));
                assertEquals(6+extraChanged,r.getLong("FILE1_ACOUNT")); assertEquals(6+extraChanged,r.getLong("FILE2_ACOUNT"));
                assertTrue(r.getString("BCOMP_READ_MODE").contains("HASH"));
                if ("HASH".equals(strategy)) {
                    assertTrue(r.getString("BCOMP_READ_MODE").contains("HASH"));
                    assertTrue(r.getString("BCOMP_READ_MODE").contains("1分区"));
                }
            }
            if ("HASH".equals(strategy)) {
                assertEquals(List.of(1,1),jdbcStagePartitions);
            }
            int resolved=tableLimit==null?globalLimit:tableLimit;
            // Two metadata jobs, then the existing full collect or the two sample reductions.
            assertEquals(resolved==-1?3:4,JdbcPartitionListener.jobs,"Timing must not materialize another RDD");
            int samples=resolved==-1?2:Math.min(2,resolved);
            String detailQuery=resolved==-1?"""
                SELECT r.LINE_RESULT,r.DETAIL_JSON,a.RESULT_DATE
                FROM TSS_BCOMP_FD_1 r JOIN TSS_BCOMP_FULL_ARCHIVE_NEW a ON a.RUN_ID=r.RUN_ID
                """:"SELECT LINE_RESULT,DETAIL_JSON,RESULT_DATE FROM TSS_BCOMP_DTL_NEW";
            var codes=new HashMap<String,Integer>();
            try(var r=s.executeQuery(detailQuery)) { while(r.next()) {
                codes.merge(r.getString("LINE_RESULT"),1,Integer::sum);
                assertNotNull(r.getString("DETAIL_JSON"));
                assertEquals("20260919",r.getString("RESULT_DATE"));
            }}
            try(var r=s.executeQuery(resolved==-1?"SELECT COUNT(*) FROM TSS_BCOMP_DTL_NEW":"SELECT COUNT(*) FROM TSS_BCOMP_FULL_ARCHIVE_NEW")) {
                assertTrue(r.next());assertEquals(0,r.getLong(1));
            }
            try(var r=s.executeQuery("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME='TSS_BCOMP_FD_1'")) {
                assertTrue(r.next());assertEquals(resolved==-1?1:0,r.getLong(1));
            }
            assertEquals(samples==0?Map.of():Map.of("4",samples+extraChanged,"2",samples,"3",samples),codes);
            try(var r=s.executeQuery("select * from TSS_BCOMP_RESULT_NEW")) {
                assertTrue(r.next());assertEquals(resolved,r.getInt("DETAIL_LIMIT"));assertEquals(6+extraChanged,r.getLong("ORIGIN_COUNT"));assertEquals(6+extraChanged,r.getLong("DESTINATION_COUNT"));
                assertEquals(2,r.getLong("ONLY_ORIGIN_COUNT"));assertEquals(2,r.getLong("ONLY_DESTINATION_COUNT"));assertEquals(2+extraChanged,r.getLong("DIFFERENT_COUNT"));
            }
            try(var r=s.executeQuery("select FIELDS_JSON,DIFFERENT_COUNT,SAMPLE_COUNT from TSS_BCOMP_FIELD_DIFF_NEW")) {
                assertTrue(r.next());
                assertEquals("[\"VAL\"]",r.getString("FIELDS_JSON"));
                assertEquals(2+extraChanged,r.getLong("DIFFERENT_COUNT"));
                assertEquals(samples+extraChanged,r.getInt("SAMPLE_COUNT"));
                assertFalse(r.next());
            }
        }
    }
    public static class JdbcPartitionListener extends SparkListener {
        static volatile List<Integer> partitions=new CopyOnWriteArrayList<>();
        static volatile int jobs;
        @Override public void onJobStart(SparkListenerJobStart event) { jobs++; }
        @Override public void onStageSubmitted(SparkListenerStageSubmitted event) {
            // Stage RDDs follow narrow dependencies only. Configuration scans are result stages.
            var stage=event.stageInfo();
            if (stage.shuffleDepId().isDefined() && JavaConverters.seqAsJavaList(stage.rddInfos()).stream()
                .anyMatch(rdd -> "JDBCRDD".equals(rdd.name()))) {
                partitions.add(stage.numTasks());
            }
        }
    }
}
