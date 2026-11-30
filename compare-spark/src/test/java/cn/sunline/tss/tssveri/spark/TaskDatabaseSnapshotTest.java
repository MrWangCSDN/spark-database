package cn.sunline.tss.tssveri.spark;

import org.apache.spark.sql.SparkSession;
import org.h2.tools.RunScript;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class TaskDatabaseSnapshotTest {
    @ParameterizedTest @ValueSource(ints={100,-1})
    void readsChosenDatabasesAndPublishesTheirTaskSnapshotInSampleAndFullModes(int limit) throws Exception {
        try(var f=new Fixture(limit)) {
            try(var sql=f.metadata.createStatement()) {
                sql.execute("UPDATE TSS_BCOMP_TASK_NEW SET ORIGIN_DATABASE_ID=3,ORIGIN_DATABASE_NAME='SIT',DESTINATION_DATABASE_ID=4,DESTINATION_DATABASE_NAME='UAT' WHERE TASK_BATCH='chosen'");
                sql.execute("INSERT INTO TSS_BCOMP_TASK_NEW(BCOMP_INDEX,TASK_BUSI_DATE,TASK_BATCH,BCOMP_TIME_NODE,TASK_STATE,ORIGIN_DATABASE_ID,DESTINATION_DATABASE_ID) VALUES(7,'20261130','decoy','D','2',1,2)");
                sql.execute("UPDATE TSS_BCOMP_DATABASE_CONFIG_NEW SET DATABASE_NAME='renamed-after-submission' WHERE DATABASE_ID=3");
            }
            run(f.arguments());
            try(var sql=f.metadata.createStatement();var rows=sql.executeQuery("SELECT ORIGIN_DATABASE_ID,ORIGIN_DATABASE_NAME,DESTINATION_DATABASE_ID,DESTINATION_DATABASE_NAME,ORIGIN_COUNT,DESTINATION_COUNT,MATCHED_COUNT,DIFFERENT_COUNT,ONLY_ORIGIN_COUNT,ONLY_DESTINATION_COUNT,DETAIL_LIMIT FROM TSS_BCOMP_RESULT_NEW WHERE BCOMP_INDEX=7")) {
                assertTrue(rows.next());
                assertEquals(3,rows.getLong(1));assertEquals("SIT",rows.getString(2));
                assertEquals(4,rows.getLong(3));assertEquals("UAT",rows.getString(4));
                assertEquals(3,rows.getLong(5));assertEquals(3,rows.getLong(6));
                assertEquals(1,rows.getLong(7));assertEquals(1,rows.getLong(8));
                assertEquals(1,rows.getLong(9));assertEquals(1,rows.getLong(10));
                assertEquals(limit,rows.getInt(11));assertFalse(rows.next());
            }
            try(var sql=f.metadata.createStatement();var rows=sql.executeQuery("SELECT TASK_BATCH,TASK_STATE FROM TSS_BCOMP_TASK_NEW ORDER BY TASK_BATCH")) {
                assertTrue(rows.next());assertEquals("chosen",rows.getString(1));assertEquals("3",rows.getString(2));
                assertTrue(rows.next());assertEquals("decoy",rows.getString(1));assertEquals("2",rows.getString(2));
            }
        }
    }

    @Test void incompleteTaskSnapshotFailsBeforePublishingAnyResult() throws Exception {
        try(var f=new Fixture(100);var sql=f.metadata.createStatement()) {
            sql.execute("UPDATE TSS_BCOMP_TASK_NEW SET ORIGIN_DATABASE_ID=3 WHERE TASK_BATCH='chosen'");
            assertThrows(Exception.class,()->run(f.arguments()));
            try(var rows=sql.executeQuery("SELECT COUNT(*) FROM TSS_BCOMP_RESULT_NEW")) {rows.next();assertEquals(0,rows.getLong(1));}
            try(var rows=sql.executeQuery("SELECT TASK_STATE,FTASK_REASON FROM TSS_BCOMP_TASK_NEW WHERE TASK_BATCH='chosen'")) {
                rows.next();assertEquals("4",rows.getString(1));
                assertTrue(rows.getString(2).contains("TASK_DATABASE_CONTEXT_INVALID"),"Incomplete connection identity needs a stable, credential-free diagnostic");
            }
        }
    }

    @Test void legacyTaskWithBothIdsNullKeepsConfigurationFallback() throws Exception {
        try(var f=new Fixture(0)) {
            run(f.arguments());
            try(var sql=f.metadata.createStatement();var rows=sql.executeQuery("SELECT ORIGIN_DATABASE_ID,DESTINATION_DATABASE_ID FROM TSS_BCOMP_RESULT_NEW")) {
                assertTrue(rows.next());assertEquals(1,rows.getLong(1));assertEquals(2,rows.getLong(2));
            }
        }
    }

    private static void run(String[] args) throws Exception {
        var previous=new HashMap<String,String>();
        Map.of("spark.master","local[2]","spark.ui.enabled","false","spark.driver.host","127.0.0.1",
            "spark.driver.bindAddress","127.0.0.1","spark.default.parallelism","2","spark.sql.shuffle.partitions","2")
            .forEach((key,value)->{previous.put(key,System.getProperty(key));System.setProperty(key,value);});
        try {SparkHandlerTable.main(args);}
        finally {
            if(SparkSession.getDefaultSession().isDefined())SparkSession.getDefaultSession().get().stop();
            SparkSession.clearActiveSession();SparkSession.clearDefaultSession();
            previous.forEach((key,value)->{if(value==null)System.clearProperty(key);else System.setProperty(key,value);});
        }
    }

    private static class Fixture implements AutoCloseable {
        final String metadataUrl="jdbc:h2:mem:task_meta_"+UUID.randomUUID();
        final String originUrl="jdbc:h2:mem:task_origin_"+UUID.randomUUID();
        final String destinationUrl="jdbc:h2:mem:task_dest_"+UUID.randomUUID();
        final Connection metadata=DriverManager.getConnection(metadataUrl,"sa","");
        final Connection origin=DriverManager.getConnection(originUrl,"sa","");
        final Connection destination=DriverManager.getConnection(destinationUrl,"sa","");
        Fixture(int limit) throws Exception {
            try(var reader=Files.newBufferedReader(Path.of("../sql/create_bcomp_new.sql"))) {RunScript.execute(metadata,reader);}
            try(var sql=metadata.createStatement()) {
                sql.execute("INSERT INTO TSS_BCOMP_DATABASE_CONFIG_NEW(DATABASE_ID,DATABASE_NAME) VALUES(1,'default-origin'),(2,'default-destination'),(3,'SIT'),(4,'UAT')");
                sql.execute("INSERT INTO TSS_BCOMP_CONF_NEW(BCOMP_INDEX,BCOMP_NAME,BCOMP_MODULE,BCOMP_SAMPLE_LIMIT) VALUES(7,'amounts','dept',"+limit+")");
                sql.execute("INSERT INTO TSS_BCOMP_TABLE_SQL_NEW(BCOMP_INDEX,ORIG_DATABASE_ID,DEST_DATABASE_ID) VALUES(7,1,2)");
                sql.execute("INSERT INTO TSS_BCOMP_FIELD_NEW(BCOMP_INDEX,FIELD_NAME,FIELD_TYPE,FIELD_OLD_INDEX,FIELD_NEW_INDEX,FIELD_INDEX_FLAG,FIELD_IGNORE_FLAG) VALUES(7,'ID','1',1,1,'1','0'),(7,'AMOUNT','1',2,2,'0','0')");
                sql.execute("INSERT INTO TSS_BCOMP_TASK_NEW(BCOMP_INDEX,TASK_BUSI_DATE,TASK_BATCH,BCOMP_TIME_NODE,TASK_STATE) VALUES(7,'20261130','chosen','D','2')");
            }
            try(var sql=origin.createStatement()) {sql.execute("CREATE TABLE A(ID VARCHAR(10),AMOUNT VARCHAR(20))");sql.execute("INSERT INTO A VALUES('1','100'),('2','200'),('3','300')");}
            try(var sql=destination.createStatement()) {sql.execute("CREATE TABLE A(ID VARCHAR(10),AMOUNT VARCHAR(20))");sql.execute("INSERT INTO A VALUES('1','100'),('2','201'),('4','400')");}
        }
        String[] arguments() {return new String[]{"task-selection",metadataUrl,"sa","","org.h2.Driver","100","7","20261130","chosen","D",originUrl,"sa","","org.h2.Driver","A",destinationUrl,"sa","","org.h2.Driver","A","20261130"};}
        @Override public void close() throws SQLException {destination.close();origin.close();metadata.close();}
    }
}
