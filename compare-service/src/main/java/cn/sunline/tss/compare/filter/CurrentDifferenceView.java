package cn.sunline.tss.compare.filter;

import cn.sunline.tss.compare.api.ApiException;
import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record CurrentDifferenceView(String state,String runId,String tableName,boolean ignoreSqlAllowed,
                                    String message,String errorCode,String revision,FilterSummary summary) {
    public static CurrentDifferenceView deferred(String run) {
        return new CurrentDifferenceView("DEFERRED",run,null,false,null,null,null,null);
    }
    public static CurrentDifferenceView unsupported(String run,String table,String reason) {
        return new CurrentDifferenceView("UNSUPPORTED",run,table,false,reason,null,null,null);
    }
    public static CurrentDifferenceView failed(String run,String table,boolean allowed,ApiException error) {
        return new CurrentDifferenceView("FAILED",run,table,allowed,error.getMessage(),error.code(),null,null);
    }
    public FilterSummary requireSummary() {
        if(summary!=null)return summary;
        if("FILTER_REVISION_CHANGED".equals(errorCode))throw ApiException.conflict(errorCode,message);
        if("FILTER_STORAGE_FAILED".equals(errorCode))throw ApiException.internal(errorCode,message,null);
        throw ApiException.unprocessable(errorCode==null?"LIVE_STATS_UNSUPPORTED":errorCode,message,null);
    }
}
