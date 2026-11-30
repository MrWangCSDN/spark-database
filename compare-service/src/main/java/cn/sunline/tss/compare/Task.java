package cn.sunline.tss.compare;

/** 原任务身份及核对日期，批次任务另保存本次所选连接；不引入新的任务ID。 */
public record Task(long index, String date, String batch, String timeNode, String verifyDate,
                   Long originDatabaseId, String originDatabaseName,
                   Long destinationDatabaseId, String destinationDatabaseName) {
    public Task(long index,String date,String batch,String timeNode,String verifyDate) {
        this(index,date,batch,timeNode,verifyDate,null,null,null,null);
    }
}
