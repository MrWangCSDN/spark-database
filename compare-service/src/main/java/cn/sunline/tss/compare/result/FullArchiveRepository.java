package cn.sunline.tss.compare.result;

import cn.sunline.tss.compare.api.*;
import cn.sunline.tss.compare.filter.CurrentDifferenceView;
import cn.sunline.tss.compare.filter.FilterSummary;
import cn.sunline.tss.compare.filter.SavedFilters;
import cn.sunline.tss.compare.metadata.MetadataSqlDialect;
import cn.sunline.tss.compare.storage.FullSampleTables;
import cn.sunline.tss.compare.storage.FullSampleStorageStatus;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.*;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StopWatch;
import javax.sql.DataSource;
import java.time.Clock;
import java.util.*;

/** Immutable published archives; all derived views are joined to a specific completed filter version. */
@Repository
public class FullArchiveRepository {
    private static final Logger log=LoggerFactory.getLogger(FullArchiveRepository.class);
    private static final String ARCHIVE_BY_ID=" FROM TSS_BCOMP_FULL_ARCHIVE_NEW WHERE RUN_ID=?";
    private static final int MAX_EXACT_PATTERNS=127;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final MetadataSqlDialect dialect;
    private final Clock clock;
    private final TransactionTemplate transaction;
    private final TransactionTemplate queryTransaction;
    private final JdbcTemplate queryJdbc;
    private final SavedFilters filters;
    public FullArchiveRepository(DataSource source,ObjectMapper json,MetadataSqlDialect dialect) {
        this(source,json,dialect,Clock.systemDefaultZone());
    }
    FullArchiveRepository(DataSource source,ObjectMapper json,MetadataSqlDialect dialect,Clock clock) {
        this(source,json,dialect,clock,SavedFilters.forDataSource(source,dialect,clock));
    }
    @Autowired
    public FullArchiveRepository(DataSource source,ObjectMapper json,MetadataSqlDialect dialect,SavedFilters filters) {
        this(source,json,dialect,Clock.systemDefaultZone(),filters);
    }
    private FullArchiveRepository(DataSource source,ObjectMapper json,MetadataSqlDialect dialect,Clock clock,SavedFilters filters) {
        this.jdbc=new JdbcTemplate(source);jdbc.setQueryTimeout(30);
        this.json=json.copy();
        this.json.getFactory().setStreamReadConstraints(com.fasterxml.jackson.core.StreamReadConstraints.builder().maxStringLength(Integer.MAX_VALUE).build());
        this.dialect=dialect;this.clock=clock;
        this.filters=filters;
        transaction=new TransactionTemplate(new DataSourceTransactionManager(source));
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        transaction.setReadOnly(true);transaction.setTimeout(30);
        queryJdbc=new JdbcTemplate(source);queryJdbc.setQueryTimeout(3);
        queryTransaction=new TransactionTemplate(new DataSourceTransactionManager(source));
        queryTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        queryTransaction.setReadOnly(true);queryTransaction.setTimeout(3);
    }
    private String cutoff() {return FullArchiveCleanup.cutoff(clock);}
    public PageResult<DailyResultSummary> list(int page,int size,Long configurationId,String date) {
        PageResult<Archive> result=transaction.execute(status->{
            var where=new StringBuilder(" WHERE PUBLISHED_AT>=? AND DETAILS_EXPIRED='0'");
            var args=new ArrayList<Object>();args.add(cutoff());
            if(configurationId!=null){where.append(" AND BCOMP_INDEX=?");args.add(configurationId);}
            if(date!=null){where.append(" AND RESULT_DATE=?");args.add(date);}
            long count=jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_FULL_ARCHIVE_NEW"+where,Long.class,args.toArray());
            var pageSql=dialect.page("SELECT * FROM TSS_BCOMP_FULL_ARCHIVE_NEW"+where+" ORDER BY PUBLISHED_AT DESC,RUN_ID DESC",(long)page*size,size);
            args.addAll(pageSql.parameters());
            return new PageResult<>(jdbc.query(pageSql.sql(),this::archive,args.toArray()),page,size,count);
        });
        return new PageResult<>(result.items().stream().map(this::enrich).toList(),page,size,result.total());
    }
    boolean exists(String runId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_FULL_ARCHIVE_NEW WHERE RUN_ID=?",Long.class,runId)>0;
    }
    private record Archive(DailyResultSummary summary,int storageVersion) {
        String recordTable(){return FullSampleTables.recordTable(summary.bcompIndex(),storageVersion);}
    }

    public DailyResultSummary exact(String runId) {return enrich(transaction.execute(status->find(runId)));}

    public CurrentDifferenceView current(String runId,boolean original) {return filters.current(runId,original);}

    private DailyResultSummary enrich(Archive archive) {
        String run=archive.summary().runId();
        var view=archive.storageVersion()==0 ? CurrentDifferenceView.unsupported(run,archive.recordTable(),"历史共享归档仅支持原始和已保存的过滤版本")
            : current(run,false);
        return archive.summary().withCurrent(view);
    }

    boolean isCurrentRevision(String run,boolean original,String revision) {return filters.isCurrentRevision(run,original,revision);}

    void requireArchive(String run) {transaction.executeWithoutResult(tx->find(run));}

    String effectiveFilter(String run,String requested,boolean original) {
        if(requested!=null)return requested;
        var archive=transaction.execute(tx->find(run));
        return archive.storageVersion()==1 ? current(run,original).requireSummary().filterId() : null;
    }


    public FullSampleStorageStatus storage(String runId) {
        return transaction.execute(status->{
            var archive=find(runId);
            return jdbc.execute((ConnectionCallback<FullSampleStorageStatus>) connection->
                FullSampleStorageStatus.inspect(connection,archive.summary().bcompIndex(),archive.storageVersion()));
        });
    }

    private Archive find(String runId) {
        var rows=jdbc.query("SELECT "+DailyResultRepository.SUMMARY_COLUMNS+",RECORD_STORAGE_VERSION"+ARCHIVE_BY_ID,this::archive,runId);
        if(rows.isEmpty())throw missing();
        return rows.get(0);
    }

    private Archive archive(java.sql.ResultSet rs,int row) throws java.sql.SQLException {
        return new Archive(requireUnexpired(DailyResultRepository.MAPPER.mapRow(rs,row)),rs.getInt("RECORD_STORAGE_VERSION"));
    }
    private DailyResultSummary requireUnexpired(DailyResultSummary row) {
        if("1".equals(row.detailsExpired())||row.publishedAt().compareTo(cutoff())<0)
            throw new ApiException(HttpStatus.GONE,"ARCHIVE_EXPIRED","全量差异存档已超过七天保留期");
        return row;
    }
    private static ApiException missing() {
        return ApiException.notFound("ARCHIVE_NOT_FOUND","全量差异存档不存在或已清理");
    }
    private void requireFilter(String runId,String filterId) {
        if(filterId==null)return;
        Long count=jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_FILTER_RUN_NEW WHERE FILTER_ID=? AND ARCHIVE_RUN_ID=? AND STATE='COMPLETE'",Long.class,filterId,runId);
        if(count==0)throw ApiException.notFound("FILTER_NOT_FOUND","此存档的过滤版本不存在");
    }
    public DailyResultRepository.Samples samples(String runId,String type,String filterId,String view,String patternId,long page,int size) {
        return samples(runId,type,filterId,view,patternId,page,size,null);
    }

    public DailyResultRepository.Samples samples(String runId,String type,String filterId,String view,String patternId,long page,int size,Long afterDiffNo) {
        var timer=new StopWatch();
        timer.start("snapshotMs");
        try {
            return transaction.execute(status->readSamplePage(runId,type,filterId,view,patternId,page,size,afterDiffNo,timer));
        } finally {
            timer.stop();
            if(timer.getTotalTimeMillis()>=1000) {
                var times=new StringJoiner(" ");
                for(var phase:timer.getTaskInfo()) times.add(phase.getTaskName()+"="+phase.getTimeMillis());
                log.info("resultBrowseSlow endpoint=archive-page page={} size={} cursor={} view={} type={} pattern={} {} elapsedMs={}",
                    page,size,afterDiffNo!=null,view,type,patternId!=null,times,timer.getTotalTimeMillis());
            }
        }
    }

    private DailyResultRepository.Samples readSamplePage(String runId,String type,String filterId,String view,String patternId,
                                                         long page,int size,Long afterDiffNo,StopWatch timer) {
        var archive=find(runId);
        var header=archive.summary();
        FilterSummary snapshot=null;
        if(archive.storageVersion()==1 && filterId!=null) {
            var pinned=filters.pinned(runId,archive.recordTable(),header.bcompIndex(),filterId);
            header=header.withCurrent(pinned);
            snapshot=pinned.requireSummary();
        } else requireFilter(runId,filterId);
        timer.stop();
        timer.start("totalMs");
        boolean remaining=filterId!=null&&"remaining".equals(view);
        boolean projectRemainingFields=remaining&&"4".equals(type);
        Long savedTotal=null;
        if(snapshot!=null && patternId==null) {
            savedTotal=snapshot.sampleCount(type,view);
        } else if(snapshot!=null && remaining) {
            savedTotal=jdbc.queryForObject("SELECT COALESCE(MAX(DIFFERENT_COUNT),0) FROM TSS_BCOMP_FILTER_PATTERN_NEW WHERE FILTER_ID=? AND PATTERN_ID=?",Long.class,filterId,patternId);
        }
        // In a completed zero-hit version, a group covering the entire category cannot narrow the page.
        boolean unchangedCategory=snapshot!=null && remaining && snapshot.hitRowCount()==0
            && (patternId==null || savedTotal!=null && savedTotal>0 && savedTotal==snapshot.sampleCount(type,view));
        boolean readOriginal=unchangedCategory || snapshot!=null && "all".equals(view);
        boolean joinFilter=filterId!=null && !readOriginal;
        // Remaining patterns belong to the filter version. An original/excluded pattern belongs to r.
        boolean pageFromFilter=joinFilter && (remaining || patternId==null);
        var sql=new StringBuilder();
        var args=new ArrayList<Object>();
        if(pageFromFilter) {
            sql.append(" FROM TSS_BCOMP_FILTER_DETAIL_NEW f WHERE f.FILTER_ID=? AND f.LINE_RESULT=?");
            args.add(filterId);
        } else {
            sql.append(" FROM ").append(archive.recordTable()).append(" r");
            if(joinFilter){sql.append(" JOIN TSS_BCOMP_FILTER_DETAIL_NEW f ON f.DIFF_NO=r.DIFF_NO AND f.LINE_RESULT=r.LINE_RESULT AND f.FILTER_ID=?");args.add(filterId);}
            sql.append(" WHERE r.RUN_ID=? AND r.LINE_RESULT=?");
            args.add(runId);
        }
        args.add(type);
        if(joinFilter&&!"all".equals(view)){sql.append(" AND f.EXCLUDED_FLAG=?");args.add("excluded".equals(view)?"1":"0");}
        if(patternId!=null && !unchangedCategory){sql.append(remaining?" AND f.REMAINING_PATTERN_ID=?":" AND r.PATTERN_ID=?");args.add(patternId);}
        long total=savedTotal!=null?savedTotal:jdbc.queryForObject("SELECT COUNT(*)"+sql,Long.class,args.toArray());
        if(total==0)return new DailyResultRepository.Samples(header,List.of(),page,size,0);
        timer.stop();
        timer.start("rowsMs");
        String pageKey=pageFromFilter?"f.DIFF_NO":"r.DIFF_NO";
        if(afterDiffNo!=null) {
            sql.append(" AND ").append(pageKey).append(">?");args.add(afterDiffNo);
            if(joinFilter && !pageFromFilter){sql.append(" AND f.DIFF_NO>?");args.add(afterDiffNo);}
        }
        String projection=projectRemainingFields ? (joinFilter?",f.REMAINING_FIELDS_JSON":",r.FIELDS_JSON") : "";
        String columns="r.COMP_INDEX_STR,r.DETAIL_JSON,r.DIFF_NO"+projection;
        String select="SELECT "+(pageFromFilter?pageKey:columns)+sql+" ORDER BY "+pageKey;
        var pageSql=afterDiffNo==null && page>0 ? dialect.page(select,Math.multiplyExact(page,size),size) : dialect.limit(select,size);
        args.addAll(pageSql.parameters());
        String rowsSql=pageSql.sql();
        if(pageFromFilter) {
            // Limit the index-only candidate set before looking up wide rows or retained-field JSON.
            rowsSql="SELECT "+columns+" FROM ("+rowsSql+") p JOIN "+archive.recordTable()
                +" r ON r.RUN_ID=? AND r.DIFF_NO=p.DIFF_NO AND r.LINE_RESULT=?";
            args.add(runId);args.add(type);
            if(projectRemainingFields) {
                rowsSql+=" JOIN TSS_BCOMP_FILTER_DETAIL_NEW f ON f.FILTER_ID=? AND f.DIFF_NO=p.DIFF_NO";
                args.add(filterId);
            }
            rowsSql+=" ORDER BY p.DIFF_NO";
        }
        List<DailyResultRepository.Sample> rows=jdbc.query(rowsSql,(rs,n)->{
            JsonNode detail=read(rs.getString(2));
            if(projectRemainingFields) {
                var kept=fields(rs.getString(4));
                detail=project(detail,joinFilter ? kept : List.copyOf(new TreeSet<>(kept)));
            }
            return new DailyResultRepository.Sample(rs.getString(1),detail,rs.getLong(3));
        },args.toArray());
        return new DailyResultRepository.Samples(header,rows,page,size,total);
    }
    private DuplicateKeys duplicateKeys(String run,String filter,String view) {
        var archive=find(run);requireFilter(run,filter);
        return DuplicateKeys.archive(jdbc,dialect,json,archive.recordTable(),run,filter,view);
    }
    DuplicateKeys.Groups duplicateGroups(String run,String filter,String view,long page,int size) {
        return transaction.execute(tx->duplicateKeys(run,filter,view).groups(page,size));
    }
    DuplicateKeys.Detail duplicateDetail(String run,String filter,String view,long ref,long originPage,long destinationPage,int size) {
        return transaction.execute(tx->duplicateKeys(run,filter,view).detail(ref,originPage,destinationPage,size));
    }
    void writeDuplicates(DailyResultSummary summary,String filter,long expected,DuplicateKeyWorkbook workbook) {
        transaction.executeWithoutResult(tx->{
            long count=duplicateKeys(summary.runId(),filter,"remaining").writeMembers(summary,workbook);
            if(count!=expected)throw ApiException.conflict("RESULT_EXPORT_FAILED","重复样本条数与当前存档版本不一致");
        });
    }
    DuplicateKeys.Sides duplicateSides(String run,String filter) {
        return duplicateKeys(run,filter,"remaining").sides();
    }

    private JsonNode project(JsonNode original,List<String> remaining) {
        if(!(original instanceof ObjectNode detail))throw corrupt();
        var output=json.createArrayNode();
        for(var field:original.path("fields"))if(remaining.contains(field.path("name").asText()))output.add(field);
        detail.set("fields",output);
        // Complete remaining names are retained even if the bounded field projection was truncated.
        detail.set("queryFields",json.valueToTree(remaining));detail.put("queryFieldsAvailable",true);
        return detail;
    }
    public List<DailyResultRepository.FieldPatternResult> patterns(String runId,String filterId,String view) {
        return transaction.execute(status->{var archive=find(runId);requireFilter(runId,filterId);return patternsInside(runId,archive.recordTable(),filterId,view);});
    }
    private List<DailyResultRepository.FieldPatternResult> patternsInside(String runId,String table,String filterId,String view) {
        List<DailyResultRepository.FieldPatternResult> patterns;
        if(filterId!=null&&"remaining".equals(view)) {
            patterns=jdbc.query("SELECT PATTERN_ID,FIELDS_JSON,DIFFERENT_COUNT FROM TSS_BCOMP_FILTER_PATTERN_NEW WHERE FILTER_ID=? ORDER BY DIFFERENT_COUNT DESC,PATTERN_ID",(rs,n)->new DailyResultRepository.FieldPatternResult(rs.getString(1),fields(rs.getString(2)),rs.getLong(3),rs.getLong(3),1),filterId);
        } else {
            String from=" FROM "+table+" r"+(filterId==null?"":" JOIN TSS_BCOMP_FILTER_DETAIL_NEW f ON f.DIFF_NO=r.DIFF_NO AND f.FILTER_ID=?")+" WHERE r.RUN_ID=? AND r.LINE_RESULT='4'"+(filterId!=null&&"excluded".equals(view)?" AND f.EXCLUDED_FLAG='1'":"");
            var args=new ArrayList<Object>();if(filterId!=null)args.add(filterId);args.add(runId);
            patterns=jdbc.query("SELECT r.PATTERN_ID,COUNT(*)"+from+" GROUP BY r.PATTERN_ID ORDER BY COUNT(*) DESC,r.PATTERN_ID",(rs,n)->{
                var one=dialect.limit("SELECT FIELDS_JSON FROM "+table+" WHERE RUN_ID=? AND PATTERN_ID=?",1);
                var values=new ArrayList<Object>();values.add(runId);values.add(rs.getString(1));values.addAll(one.parameters());
                String names=jdbc.queryForObject(one.sql(),String.class,values.toArray());
                return new DailyResultRepository.FieldPatternResult(rs.getString(1),fields(names),rs.getLong(2),rs.getLong(2),1);
            },args.toArray());
        }
        if(patterns.size()<=MAX_EXACT_PATTERNS)return patterns;
        var result=new ArrayList<>(patterns.subList(0,MAX_EXACT_PATTERNS));long count=0;
        for(int i=MAX_EXACT_PATTERNS;i<patterns.size();i++)count=Math.addExact(count,patterns.get(i).differentCount());
        result.add(new DailyResultRepository.FieldPatternResult("__OTHER__",List.of(),count,count,patterns.size()-MAX_EXACT_PATTERNS));return List.copyOf(result);
    }
    DailyResultRepository.QueryRun queryRun(String runId) {
        return queryTransaction.execute(status->queryRunInside(runId).run());
    }
    private record ArchivedQuery(DailyResultRepository.QueryRun run,String table) {}
    private ArchivedQuery queryRunInside(String runId) {
        var rows=queryJdbc.query("SELECT *"+ARCHIVE_BY_ID,(rs,n)->{
            var archive=archive(rs,n);
            return new ArchivedQuery(new DailyResultRepository.QueryRun(archive.summary(),
                RecordQuerySnapshot.parse(json,rs.getString("QUERY_CONTEXT_JSON"))),archive.recordTable());
        },runId);
        if(rows.isEmpty())throw missing();
        return rows.get(0);
    }
    DailyResultRepository.QueryData recordQueryData(String runId,String type,long number) {return recordQueryData(runId,type,number,null);}
    DailyResultRepository.QueryData recordQueryData(String runId,String type,long number,String filterId) {
        return queryTransaction.execute(status->{
            var archived=queryRunInside(runId);requireFilter(runId,filterId);var run=archived.run();var context=run.context();
            if(context==null)throw ApiException.unprocessable("KEY_LOOKUP_UNAVAILABLE",RecordQuerySnapshot.unavailableReason(),null);
            var rows=queryJdbc.query("SELECT ORIGIN_ROW_JSON,DESTINATION_ROW_JSON,FIELDS_JSON FROM "+archived.table()+" WHERE RUN_ID=? AND LINE_RESULT=? AND DIFF_NO=?",(rs,n)->new String[]{rs.getString(1),rs.getString(2),rs.getString(3)},runId,type,number);
            if(rows.isEmpty())throw ApiException.notFound("SAMPLE_NOT_FOUND","此差异记录不存在或已过期");
            var row=rows.get(0);JsonNode a=row[0]==null?null:read(row[0]),b=row[1]==null?null:read(row[1]);
            if(a!=null&&(!a.isArray()||a.size()!=context.fields().size())||b!=null&&(!b.isArray()||b.size()!=context.fields().size()))throw corrupt();
            if((a==null)!= "2".equals(type)||(b==null)!= "3".equals(type))throw corrupt();
            var keys=new ArrayList<RecordQuerySnapshot.Key>();
            int keyBytes=0;
            for(int i=0;i<context.fields().size();i++){
                var f=context.fields().get(i);if(f.key()){
                    String av=rawValue(a,i),bv=rawValue(b,i);keyBytes+=RecordQuerySnapshot.utf8Bytes(av)+RecordQuerySnapshot.utf8Bytes(bv);
                    if(keyBytes>16384)throw ApiException.unprocessable("KEY_LOOKUP_UNAVAILABLE","此记录业务键过长，无法回查",null);
                    keys.add(new RecordQuerySnapshot.Key(f,av,bv));
                }
            }
            var names=new HashSet<>(fields(row[2]));
            if(filterId!=null) {
                var matches=queryJdbc.query("SELECT EXCLUDED_FLAG,REMAINING_FIELDS_JSON FROM TSS_BCOMP_FILTER_DETAIL_NEW WHERE FILTER_ID=? AND DIFF_NO=? AND LINE_RESULT=?",
                    (rs,n)->new String[]{rs.getString(1),rs.getString(2)},filterId,number,type);
                if(matches.isEmpty())throw ApiException.notFound("SAMPLE_NOT_FOUND","此过滤版本没有该差异记录");
                if("4".equals(type) && "0".equals(matches.get(0)[0])) {
                    names.clear();
                    names.addAll(fields(matches.get(0)[1]));
                }
            }
            if(!"4".equals(type))context.fields().forEach(f->names.add(f.name()));
            var targets=new ArrayList<DailyResultRepository.QueryTarget>();var s=run.summary();
            if(!"2".equals(type))targets.add(DailyResultRepository.queryTarget(queryJdbc,true,s.originDatabaseId(),s.originDatabaseName()));
            if(!"3".equals(type))targets.add(DailyResultRepository.queryTarget(queryJdbc,false,s.destinationDatabaseId(),s.destinationDatabaseName()));
            return new DailyResultRepository.QueryData(context,new RecordQuerySnapshot.Sample(List.copyOf(keys),Set.copyOf(names)),List.copyOf(targets));
        });
    }
    private String rawValue(JsonNode array,int pos) {
        if(array==null||array.get(pos).isNull())return null;
        if(!array.get(pos).isTextual())throw corrupt();return array.get(pos).textValue();
    }
    record RuleRow(String name,String conditionSql,String action,long version,long count,String invalidReason) {}
    record ExportSnapshot(DailyResultSummary summary,String filterId,JsonNode filter,Map<String,Long> fields,List<RuleRow> hits,boolean dedicated) {
        String versionLabel() {return filterId==null?"raw":filterId;}
    }
    ExportSnapshot export(String runId,String filterId) {
        return transaction.execute(status->{
            var archive=find(runId);requireFilter(runId,filterId);
            var counts=new TreeMap<String,Long>();var hits=new ArrayList<RuleRow>();JsonNode filter=null;
            if(filterId==null){
                jdbc.query("SELECT FIELDS_JSON FROM "+archive.recordTable()+" WHERE RUN_ID=? AND LINE_RESULT='4'",(RowCallbackHandler)rs->fields(rs.getString(1)).forEach(f->counts.merge(f,1L,Math::addExact)),runId);
            } else {
                var data=jdbc.queryForMap("SELECT * FROM TSS_BCOMP_FILTER_RUN_NEW WHERE FILTER_ID=?",filterId);
                var node=json.createObjectNode();
                node.put("revision",String.valueOf(data.get("REQUEST_ID")).startsWith("!")?String.valueOf(data.get("REQUEST_HASH")):filterId);
                for(String key:List.of("ORIGINAL_ONLY_ORIGIN_COUNT","ORIGINAL_ONLY_DESTINATION_COUNT","ORIGINAL_DIFFERENT_COUNT","ORIGINAL_DUPLICATE_COUNT","REMAINING_DUPLICATE_COUNT","REMAINING_ONLY_ORIGIN_COUNT","REMAINING_ONLY_DESTINATION_COUNT","REMAINING_DIFFERENT_COUNT","HIT_ROW_COUNT","EXCLUDED_ROW_COUNT"))node.put(key,((Number)data.get(key)).longValue());
                var fieldCounts=read(jdbc.queryForObject("SELECT FIELD_COUNTS_JSON FROM TSS_BCOMP_FILTER_RUN_NEW WHERE FILTER_ID=?",String.class,filterId));
                fieldCounts.fields().forEachRemaining(e->{if(!e.getValue().canConvertToLong())throw corrupt();counts.put(e.getKey(),e.getValue().longValue());});
                var rules=read(jdbc.queryForObject("SELECT RULES_JSON FROM TSS_BCOMP_FILTER_RUN_NEW WHERE FILTER_ID=?",String.class,filterId));
                var byRule=new HashMap<String,Long>();jdbc.query("SELECT RULE_ID,COUNT(*) FROM TSS_BCOMP_FILTER_HIT_NEW WHERE FILTER_ID=? GROUP BY RULE_ID",(RowCallbackHandler)rs->byRule.put(rs.getString(1),rs.getLong(2)),filterId);
                for(var rule:rules)hits.add(new RuleRow(rule.path("name").asText(),rule.path("conditionSql").asText(),
                    rule.path("action").asText(),rule.path("version").asLong(),byRule.getOrDefault(rule.path("ruleId").asText(),0L),
                    rule.path("invalidReason").asText(null)));
                filter=node;
            }
            return new ExportSnapshot(archive.summary(),filterId,filter,Map.copyOf(counts),List.copyOf(hits),archive.storageVersion()==1);
        });
    }
    private JsonNode read(String value) {
        try{return RecordQuerySnapshot.read(json,value);}catch(java.io.IOException|IllegalArgumentException error){throw corrupt();}
    }
    private List<String> fields(String value) {
        JsonNode node=read(value);if(!node.isArray())throw corrupt();var result=new ArrayList<String>();
        for(var name:node){if(!name.isTextual())throw corrupt();result.add(name.textValue());}return List.copyOf(result);
    }
    private static ApiException corrupt(){return ApiException.unprocessable("ARCHIVE_ROW_INVALID","存档记录格式不完整，请重新比对",null);}
}
