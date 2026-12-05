package cn.sunline.tss.tssveri.spark;

import java.io.Serializable;

/** One distinct comparison row with its distributed occurrence count. */
public final class CountedRow implements Serializable {
    public String businessKey;
    public String[] values;
    public long count;
    public boolean multiset;
    public boolean originSide;
    public long duplicateOriginCount, duplicateDestinationCount;

    public CountedRow() {}

    CountedRow(String businessKey,String[] values,boolean multiset) {
        this.businessKey=businessKey;
        this.values=values;
        this.multiset=multiset;
        this.count=1;
    }

    boolean duplicate() { return duplicateOriginCount > 1 || duplicateDestinationCount > 1; }

    CountedRow merge(CountedRow other) {
        count=Math.addExact(count,other.count);
        return this;
    }
}
