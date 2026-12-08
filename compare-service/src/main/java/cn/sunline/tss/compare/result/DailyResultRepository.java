package cn.sunline.tss.compare.result;

import cn.sunline.tss.compare.Database;
import cn.sunline.tss.compare.filter.CurrentDifferenceView;
import cn.sunline.tss.compare.api.ApiException;
import cn.sunline.tss.compare.api.PageResult;
import cn.sunline.tss.compare.metadata.MetadataDbType;
import cn.sunline.tss.compare.metadata.MetadataSqlDialect;
import cn.sunline.tss.compare.storage.FullSampleTables;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.*;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.TransactionDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import javax.sql.DataSource;
import java.time.Clock;
import java.util.*;

@Repository
public class DailyResultRepository {
    private static final Logger log=LoggerFactory.getLogger(DailyResultRepository.class);
    private final JdbcTemplate jdbc;
    private final JdbcTemplate maintenance;
    private final TransactionTemplate transaction;
    private final TransactionTemplate exportTransaction;
    private final TransactionTemplate sampleTransaction;
    private final TransactionTemplate recordQueryTransaction;
    private final ObjectMapper json;
    private final MetadataSqlDialect dialect;
    private final FullArchiveRepository archives;
    private final Clock clock;
    FullArchiveRepository archives(){return archives;}
    static final String SUMMARY_COLUMNS="""
        BCOMP_INDEX,RESULT_DATE,RUN_ID,TASK_BUSI_DATE,TASK_BATCH,TIME_NODE,CONFIGURATION_NAME,CONFIGURATION_MODULE,
        REVISER_NAME,REVISER_USERNAME,ORIGIN_DATABASE_ID,ORIGIN_DATABASE_NAME,DESTINATION_DATABASE_ID,DESTINATION_DATABASE_NAME,
        ORIGIN_COUNT,DESTINATION_COUNT,MATCHED_COUNT,ONLY_ORIGIN_COUNT,ONLY_DESTINATION_COUNT,DIFFERENT_COUNT,DETAIL_LIMIT,
        ORIGIN_SAMPLES,DESTINATION_SAMPLES,DIFFERENT_SAMPLES,PUBLISHED_AT,DETAILS_EXPIRED,SOURCE_TABLE_NAME,
        CONFIGURATION_DISPLAY_NAME,CONFIGURATION_SCOPE,DUPLICATE_ORIGIN_COUNT,DUPLICATE_DESTINATION_COUNT,
        DUPLICATE_SAMPLES,FULL_ARCHIVE_VERSION
        """;
    static final RowMapper<DailyResultSummary> MAPPER=(rs,n)->new DailyResultSummary(
        rs.getLong("BCOMP_INDEX"),rs.getString("RESULT_DATE"),rs.getString("RUN_ID"),rs.getString("TASK_BUSI_DATE"),
        rs.getString("TASK_BATCH"),rs.getString("TIME_NODE"),rs.getString("CONFIGURATION_NAME"),rs.getString("CONFIGURATION_MODULE"),
        rs.getString("REVISER_NAME"),rs.getString("REVISER_USERNAME"),rs.getObject("ORIGIN_DATABASE_ID",Long.class),
        rs.getString("ORIGIN_DATABASE_NAME"),rs.getObject("DESTINATION_DATABASE_ID",Long.class),rs.getString("DESTINATION_DATABASE_NAME"),
        rs.getLong("ORIGIN_COUNT"),rs.getLong("DESTINATION_COUNT"),rs.getLong("MATCHED_COUNT"),rs.getLong("ONLY_ORIGIN_COUNT"),
        rs.getLong("ONLY_DESTINATION_COUNT"),rs.getLong("DIFFERENT_COUNT"),rs.getInt("DETAIL_LIMIT"),rs.getLong("ORIGIN_SAMPLES"),
        rs.getLong("DESTINATION_SAMPLES"),rs.getLong("DIFFERENT_SAMPLES"),rs.getString("PUBLISHED_AT"),rs.getString("DETAILS_EXPIRED"),rs.getString("SOURCE_TABLE_NAME"),rs.getString("CONFIGURATION_DISPLAY_NAME"),rs.getString("CONFIGURATION_SCOPE"),
        rs.getLong("DUPLICATE_ORIGIN_COUNT"),rs.getLong("DUPLICATE_DESTINATION_COUNT"),rs.getLong("DUPLICATE_SAMPLES"),rs.getInt("FULL_ARCHIVE_VERSION")==1,null);
    public DailyResultRepository(DataSource source,ObjectMapper json) {
        this(source, json, MetadataSqlDialect.forType(MetadataDbType.GAUSSDB));
    }
    public DailyResultRepository(DataSource source,ObjectMapper json, MetadataSqlDialect dialect) {
        this(source,json,dialect,new FullArchiveRepository(source,json,dialect));
    }
    public DailyResultRepository(DataSource source,ObjectMapper json,MetadataSqlDialect dialect,Clock clock) {
        this(source,json,dialect,new FullArchiveRepository(source,json,dialect,clock),clock);
    }
    @Autowired
    public DailyResultRepository(DataSource source,ObjectMapper json,MetadataSqlDialect dialect,FullArchiveRepository archives) {
        this(source,json,dialect,archives,Clock.systemDefaultZone());
    }
    private DailyResultRepository(DataSource source,ObjectMapper json,MetadataSqlDialect dialect,FullArchiveRepository archives,Clock clock) {
        jdbc=new JdbcTemplate(source);jdbc.setQueryTimeout(30);
        maintenance=new JdbcTemplate(source);
        var manager=new DataSourceTransactionManager(source);
        transaction=new TransactionTemplate(manager);this.json=json;this.dialect=dialect;
        this.archives=archives;
        this.clock=Objects.requireNonNull(clock);
        exportTransaction=new TransactionTemplate(manager);
        exportTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        exportTransaction.setTimeout(30);
        sampleTransaction=new TransactionTemplate(manager);
        sampleTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        sampleTransaction.setReadOnly(true);
        recordQueryTransaction=new TransactionTemplate(manager,sampleTransaction);
        recordQueryTransaction.setTimeout(3);
    }
    public record ConnectionGroup(Long originDatabaseId,String originDatabaseName,Long destinationDatabaseId,String destinationDatabaseName,long objectCount) {}
    public record Results(PageResult<DailyResultSummary> results,List<ConnectionGroup> connections) {}
    public record Sample(String businessKey,JsonNode detail,long sampleNo) {}
    public record Samples(DailyResultSummary summary,List<Sample> items,long page,int size,long total) {}
    public Results list(String date,int page,int size) {
        return list(date,page,size,null,null,null);
    }
    public Results list(String date,int page,int size,String domain,String configurationName,String reviser) {
        return list(date,page,size,domain,configurationName,reviser,false);
    }
    public Results list(String date,int page,int size,String domain,String configurationName,String reviser,boolean summaryOnly) {
        var where=new StringBuilder(" WHERE RESULT_DATE=?");
        var args=new ArrayList<Object>();args.add(date);
        if(domain!=null&&!domain.isBlank()) {
            where.append(" AND (LOWER(COALESCE(CONFIGURATION_MODULE,'')) LIKE ? ESCAPE '!' OR LOWER(CASE LOWER(CONFIGURATION_MODULE) WHEN 'dept' THEN '存款组' WHEN 'loan' THEN '贷款组' WHEN 'comm' THEN '公共组' WHEN 'sett' THEN '结算组' WHEN 'platform' THEN '平台组' ELSE COALESCE(CONFIGURATION_MODULE,'') END) LIKE ? ESCAPE '!')");
            String value=contains(domain);args.add(value);args.add(value);
        }
        if(configurationName!=null&&!configurationName.isBlank()) {
            where.append(" AND (LOWER(COALESCE(CONFIGURATION_NAME,'')) LIKE ? ESCAPE '!' OR LOWER(COALESCE(SOURCE_TABLE_NAME,'')) LIKE ? ESCAPE '!' OR LOWER(COALESCE(CONFIGURATION_DISPLAY_NAME,'')) LIKE ? ESCAPE '!')");String value=contains(configurationName);args.add(value);args.add(value);args.add(value);
        }
        if(reviser!=null&&!reviser.isBlank()) {
            where.append(" AND (LOWER(COALESCE(REVISER_NAME,'')) LIKE ? ESCAPE '!' OR LOWER(COALESCE(REVISER_USERNAME,'')) LIKE ? ESCAPE '!')");
            String value=contains(reviser);args.add(value);args.add(value);
        }
        long total=jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_RESULT_NEW"+where,Long.class,args.toArray());
        var pageSql=dialect.page("SELECT "+SUMMARY_COLUMNS+" FROM TSS_BCOMP_RESULT_NEW"+where+" ORDER BY BCOMP_INDEX",(long)page*size,size);
        var pageArgs=new ArrayList<>(args);pageArgs.addAll(pageSql.parameters());
        var items=jdbc.query(pageSql.sql(),MAPPER,pageArgs.toArray());
        var groups=jdbc.query("SELECT ORIGIN_DATABASE_ID,ORIGIN_DATABASE_NAME,DESTINATION_DATABASE_ID,DESTINATION_DATABASE_NAME,COUNT(*) FROM TSS_BCOMP_RESULT_NEW"+where+" GROUP BY ORIGIN_DATABASE_ID,ORIGIN_DATABASE_NAME,DESTINATION_DATABASE_ID,DESTINATION_DATABASE_NAME ORDER BY ORIGIN_DATABASE_ID,DESTINATION_DATABASE_ID",
            (rs,n)->new ConnectionGroup(rs.getObject(1,Long.class),rs.getString(2),rs.getObject(3,Long.class),rs.getString(4),rs.getLong(5)),args.toArray());
        var summaries=summaryOnly ? summariesOnly(items) : items.stream().map(this::enrich).toList();
        return new Results(new PageResult<>(summaries,page,size,total),groups);
    }

    private record ArchiveStatus(String publishedAt,boolean expired,int storageVersion) {}

    /** Check archive retention and presence once for the whole page, without reading rules or wide record payloads. */
    private List<DailyResultSummary> summariesOnly(List<DailyResultSummary> rows) {
        var ids=rows.stream().filter(row->row.detailLimit()==-1).map(DailyResultSummary::runId).toList();
        Map<String,ArchiveStatus> byRun=new HashMap<>();
        if(!ids.isEmpty()) {
            String placeholders=String.join(",",Collections.nCopies(ids.size(),"?"));
            jdbc.query("SELECT RUN_ID,PUBLISHED_AT,DETAILS_EXPIRED,RECORD_STORAGE_VERSION FROM TSS_BCOMP_FULL_ARCHIVE_NEW WHERE RUN_ID IN ("+placeholders+")",
                rs->{byRun.put(rs.getString(1),new ArchiveStatus(rs.getString(2),"1".equals(rs.getString(3)),rs.getInt(4)));},ids.toArray());
        }
        String cutoff=DifferenceRetention.cutoff(clock);
        return rows.stream().map(row->summaryOnly(row,byRun.get(row.runId()),cutoff)).toList();
    }

    private DailyResultSummary summaryOnly(DailyResultSummary row,ArchiveStatus archive,String cutoff) {
        if(row.detailLimit()!=-1 || (archive==null && !row.archivePublished()))return enrich(row,row.archivePublished());
        String run=row.runId();
        if(archive==null)
            return row.withCurrent(CurrentDifferenceView.failed(run,null,false,ApiException.notFound("ARCHIVE_NOT_FOUND","全量差异存档不存在")));
        if("1".equals(row.detailsExpired()) || archive.expired() || DifferenceRetention.expired(archive.publishedAt(),cutoff))
            return row.withCurrent(CurrentDifferenceView.failed(run,null,false,new ApiException(org.springframework.http.HttpStatus.GONE,
                "ARCHIVE_EXPIRED","全量差异存档已超过七天保留期")));
        if(archive.storageVersion()==0)
            return row.withCurrent(CurrentDifferenceView.unsupported(run,FullSampleTables.recordTable(row.bcompIndex(),0),
                "历史共享归档不支持专表实时统计，可查看原始明细或已保存的过滤版本"));
        return row.withCurrent(CurrentDifferenceView.deferred(run));
    }
    private static String contains(String value) {
        return "%"+value.trim().toLowerCase(Locale.ROOT).replace("!","!!").replace("%","!%").replace("_","!_")+"%";
    }
    public DailyResultSummary exact(long index,String date) { return exact(index,date,false); }
    public DailyResultSummary exact(long index,String date,boolean summaryOnly) {
        var row=find(index,date,false);
        return summaryOnly ? summariesOnly(List.of(row)).get(0) : enrich(row);
    }

    private DailyResultSummary enrich(DailyResultSummary header) {return enrich(header,hasPublishedArchive(header));}

    private DailyResultSummary enrich(DailyResultSummary header,boolean hasArchive) {
        if(!hasArchive && samplesExpired(header))header=header.expiredSamples();
        if(header.detailLimit()!=-1)return header;
        String run=header.runId();
        if("1".equals(header.detailsExpired()))
            return header.withCurrent(CurrentDifferenceView.unsupported(run,null,"归档明细已过期，仅保留核对时原始汇总"));
        if(!hasArchive)
            return header.withCurrent(CurrentDifferenceView.unsupported(run,null,"历史明细不支持专表实时统计"));
        try {
            return header.withCurrent(archives.current(run,false));
        } catch(ApiException error) {
            return header.withCurrent(CurrentDifferenceView.failed(run,null,false,error));
        }
    }

    private DailyResultSummary effectiveSummary(DailyResultSummary header) {
        return !hasPublishedArchive(header) && samplesExpired(header)?header.expiredSamples():header;
    }
    private boolean hasPublishedArchive(DailyResultSummary header) {
        return header.archivePublished() || (header.detailLimit()==-1 && archives.exists(header.runId()));
    }

    private boolean samplesExpired(DailyResultSummary summary) {
        return "1".equals(summary.detailsExpired()) || DifferenceRetention.expired(summary.publishedAt(),DifferenceRetention.cutoff(clock));
    }

    private String dailyFilter(long index,String date,String run,String requested) {
        // Only an implicit filter may need to be materialized before the read transaction.
        if(requested!=null)return requested;
        var header=find(index,date,false);
        requireVersion(header,run);
        if(header.archivePublished() || archives.exists(run))
            return archives.effectiveFilter(run,null,false);
        return null;
    }

    private boolean hasArchiveForFilter(DailyResultSummary summary,String filter) {
        if(summary.archivePublished() || archives.exists(summary.runId()))return true;
        if(filter!=null)throw ApiException.notFound("FILTER_NOT_FOUND","该结果没有对应的过滤版本");
        return false;
    }

    private record ExportResult(DailyResultSummary summary,int version,int fieldCountSize) {}
    public DailyResultExportSnapshot exportSnapshot(String date) {return exportSnapshot(date,false);}
    public DailyResultExportSnapshot exportSnapshot(String date,boolean original) {
        try {
            var runs=jdbc.queryForList("""
                SELECT r.RUN_ID FROM TSS_BCOMP_RESULT_NEW r LEFT JOIN TSS_BCOMP_FULL_ARCHIVE_NEW a ON a.RUN_ID=r.RUN_ID
                WHERE r.RESULT_DATE=? AND (a.RECORD_STORAGE_VERSION=1 OR (a.RUN_ID IS NULL AND r.FULL_ARCHIVE_VERSION=1))
                ORDER BY r.BCOMP_INDEX
                """,String.class,date);
            var revisions=new HashMap<String,CurrentDifferenceView>();
            for(String run:runs) {
                var current=archives.current(run,original);
                current.requireSummary();
                revisions.put(run,current);
            }
            return exportTransaction.execute(status->readExportSnapshot(date,original,revisions));
        }
        catch(ApiException error){throw error;}
        catch(RuntimeException error){throw ApiException.internal("RESULT_EXPORT_FAILED","读取每日核对字段统计失败，请根据日志检查结果结构及版本",error);}
    }
    private DailyResultExportSnapshot readExportSnapshot(String date,boolean original,Map<String,CurrentDifferenceView> revisions) {
        var rows=jdbc.query("SELECT * FROM TSS_BCOMP_RESULT_NEW WHERE RESULT_DATE=? ORDER BY BCOMP_INDEX FOR UPDATE",
            (rs,n)->new ExportResult(MAPPER.mapRow(rs,n),rs.getInt("FIELD_COUNTS_VERSION"),rs.getInt("FIELD_COUNTS_SIZE")),date);
        if(rows.isEmpty()) return new DailyResultExportSnapshot(List.of());
        var dedicated=new HashSet<>(jdbc.queryForList("""
            SELECT r.RUN_ID FROM TSS_BCOMP_RESULT_NEW r LEFT JOIN TSS_BCOMP_FULL_ARCHIVE_NEW a ON a.RUN_ID=r.RUN_ID
            WHERE r.RESULT_DATE=? AND (a.RECORD_STORAGE_VERSION=1 OR (a.RUN_ID IS NULL AND r.FULL_ARCHIVE_VERSION=1))
            """,String.class,date));
        if(!dedicated.equals(revisions.keySet()))throw ApiException.conflict("RESULT_REPLACED","导出期间结果已更新，请重新导出");
        for(var entry:revisions.entrySet()) {
            if(!archives.isCurrentRevision(entry.getKey(),original,entry.getValue().revision()))
                throw ApiException.conflict("FILTER_REVISION_CHANGED","导出期间规则已更新，请重新导出");
        }
        var legacy=new LinkedHashMap<Long,ExportResult>();
        for(var row:rows) {
            if(!dedicated.contains(row.summary().runId()))legacy.put(row.summary().bcompIndex(),row);
        }
        var counts=new HashMap<Long,List<DailyResultFieldCounts.StoredFieldCount>>();
        if(legacy.values().stream().anyMatch(row->row.version()==1)) {
            jdbc.query("SELECT BCOMP_INDEX,RUN_ID,FIELD_NAME,DIFFERENT_COUNT FROM TSS_BCOMP_FIELD_COUNT_NEW WHERE RESULT_DATE=?",
            (RowCallbackHandler)rs->{
                long index=rs.getLong(1);
                if(legacy.containsKey(index)) counts.computeIfAbsent(index,ignored->new ArrayList<>())
                    .add(new DailyResultFieldCounts.StoredFieldCount(rs.getString(2),rs.getString(3),rs.getLong(4)));
            },date);
        }
        var patterns=new HashMap<Long,List<FieldPatternResult>>();
        if(legacy.values().stream().anyMatch(row->row.version()==0&&row.summary().differentCount()>0)) {
            jdbc.query("SELECT f.BCOMP_INDEX,f.RUN_ID,f.PATTERN_ID,f.FIELDS_JSON,f.DIFFERENT_COUNT,f.SAMPLE_COUNT,f.COLLAPSED_PATTERN_COUNT FROM TSS_BCOMP_FIELD_DIFF_NEW f JOIN TSS_BCOMP_RESULT_NEW r ON r.BCOMP_INDEX=f.BCOMP_INDEX AND r.RESULT_DATE=f.RESULT_DATE WHERE f.RESULT_DATE=? AND r.FIELD_COUNTS_VERSION=0 AND r.DIFFERENT_COUNT>0",
                (RowCallbackHandler)rs->{
                    long index=rs.getLong(1);var row=legacy.get(index);
                    if(row==null) return;
                    if(!row.summary().runId().equals(rs.getString(2))) {
                        log.warn("Daily result export invalid: date={}, configurationId={}, reason=legacy_run_mismatch",date,index);
                        throw ApiException.internal("RESULT_EXPORT_FAILED","历史字段组合结果版本不一致",null);
                    }
                    try {
                        patterns.computeIfAbsent(index,ignored->new ArrayList<>()).add(new FieldPatternResult(
                            rs.getString(3),parseExportFields(rs.getString(4)),rs.getLong(5),rs.getLong(6),rs.getLong(7)));
                    } catch(java.sql.SQLException error) {
                        log.warn("Daily result export invalid: date={}, configurationId={}, reason=legacy_pattern_read_failed",date,index);
                        throw error;
                    }
                },date);
        }
        var results=new ArrayList<DailyResultExportSnapshot.TableResult>();
        var unavailable=new ArrayList<String>();
        int unavailableCount=0;
        for(var row:rows) {
            var summary=effectiveSummary(row.summary());long index=summary.bcompIndex();
            var current=revisions.get(summary.runId());
            if(current!=null) {
                var filter=current.summary();
                var sides=filter.remainingDuplicateCount()==0 ? new DuplicateKeys.Sides(0,0)
                    : archives.duplicateSides(summary.runId(),filter.filterId());
                results.add(new DailyResultExportSnapshot.TableResult(summary.withCurrent(current),filter.fieldCounts(),sides.origin(),sides.destination()));
                continue;
            }
            try {
                var storedCounts=counts.getOrDefault(index,List.of());
                if(row.version()==1 && row.fieldCountSize()!=storedCounts.size())
                    throw ApiException.internal("RESULT_EXPORT_FAILED","字段统计记录数与发布清单不一致",null);
                results.add(new DailyResultExportSnapshot.TableResult(summary,DailyResultFieldCounts.resolve(summary,row.version(),
                    storedCounts,patterns.getOrDefault(index,List.of()))));
            } catch(ApiException error) {
                // Resolver messages are fixed validation reasons, never business values or SQL.
                log.warn("Daily result export invalid: date={}, configurationId={}, code={}, reason={}",date,index,error.code(),error.getMessage());
                if(!"FIELD_COUNTS_UNAVAILABLE".equals(error.code())) throw error;
                unavailableCount++;
                if(unavailable.size()<10) unavailable.add(summary.configurationName()+"（配置"+index+"）");
            }
        }
        if(unavailableCount>0) throw ApiException.conflict("FIELD_COUNTS_UNAVAILABLE",date+" 的 "+unavailableCount+
            " 张核对表缺少完整字段统计："+String.join("、",unavailable)+
            (unavailableCount>10?"，其余"+(unavailableCount-10)+"张":"")+"。请重新核对后导出。");
        return new DailyResultExportSnapshot(results);
    }
    private DailyResultSummary find(long index,String date,boolean lock) {
        return find(jdbc,index,date,lock);
    }
    private DailyResultSummary find(JdbcTemplate queries,long index,String date,boolean lock) {
        var rows=queries.query("SELECT "+SUMMARY_COLUMNS+" FROM TSS_BCOMP_RESULT_NEW WHERE BCOMP_INDEX=? AND RESULT_DATE=?"+(lock?" FOR UPDATE":""),MAPPER,index,date);
        if(rows.isEmpty()) throw ApiException.notFound("RESULT_NOT_FOUND","该核对日期尚无成功发布的结果");
        return rows.get(0);
    }
    public record FieldPatternResult(String patternId,List<String> fields,long differentCount,long sampleCount,long collapsedPatternCount) {}
    public List<FieldPatternResult> fieldPatterns(long index,String date,String version) {return fieldPatterns(index,date,version,null);}
    public List<FieldPatternResult> fieldPatterns(long index,String date,String version,String requested) {
        String filter=dailyFilter(index,date,version,requested);
        return sampleTransaction.execute(status->{
            var summary=find(index,date,false);
            requireVersion(summary,version);
            if(hasArchiveForFilter(summary,filter))return archives.patterns(version,filter,"remaining");
            boolean expired=samplesExpired(summary);
            return jdbc.query("SELECT PATTERN_ID,FIELDS_JSON,DIFFERENT_COUNT,SAMPLE_COUNT,COLLAPSED_PATTERN_COUNT FROM TSS_BCOMP_FIELD_DIFF_NEW WHERE BCOMP_INDEX=? AND RESULT_DATE=? AND RUN_ID=? ORDER BY CASE WHEN PATTERN_ID='__OTHER__' THEN 1 ELSE 0 END,DIFFERENT_COUNT DESC,PATTERN_ID ASC",
                (rs,n)->new FieldPatternResult(rs.getString(1),parseFields(rs.getString(2)),rs.getLong(3),expired?0:rs.getLong(4),rs.getLong(5)),index,date,version);
        });
    }
    private List<String> parseExportFields(String value) throws java.sql.SQLException {
        try {
            JsonNode root=json.readerFor(JsonNode.class)
                .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(value);
            if(root==null||!root.isArray()) throw new java.sql.SQLException("差异字段组合必须是字符串数组");
            var fields=new ArrayList<String>();
            for(JsonNode field:root) {
                if(!field.isTextual()) throw new java.sql.SQLException("差异字段组合成员必须是字符串");
                fields.add(field.textValue());
            }
            return fields;
        } catch(java.io.IOException error){throw new java.sql.SQLException("差异字段组合格式错误",error);}
    }
    private List<String> parseFields(String value) throws java.sql.SQLException {
        try {return json.readValue(value,new com.fasterxml.jackson.core.type.TypeReference<List<String>>(){});}
        catch(java.io.IOException error){throw new java.sql.SQLException("差异字段组合格式错误",error);}
    }
    private static void requireVersion(DailyResultSummary summary,String version) {
        if(!summary.runId().equals(version)) throw ApiException.conflict("RESULT_REPLACED","当天结果已更新，请刷新后查看");
    }
    public Samples samples(long index,String date,String type,String version,String patternId,long page,int size) {
        return samples(index,date,type,version,patternId,page,size,null);
    }
    public Samples samples(long index,String date,String type,String version,String patternId,long page,int size,String requested) {
        return samples(index,date,type,version,patternId,page,size,requested,null);
    }
    public Samples samples(long index,String date,String type,String version,String patternId,long page,int size,String requested,Long afterDiffNo) {
        String filter=dailyFilter(index,date,version,requested);
        return sampleTransaction.execute(status->{
            var summary=find(index,date,false);
            requireVersion(summary,version);
            if(hasArchiveForFilter(summary,filter))return archives.samples(version,type,filter,"remaining",patternId,page,size,afterDiffNo);
            summary=effectiveSummary(summary);
            if("1".equals(summary.detailsExpired()))return new Samples(summary,List.of(),page,size,0);
            if(patternId!=null && !"4".equals(type)) throw ApiException.badRequest("INVALID_PATTERN","只有字段差异支持组合筛选");
            long total;
            if(patternId!=null) {
                var counts=jdbc.query("SELECT SAMPLE_COUNT FROM TSS_BCOMP_FIELD_DIFF_NEW WHERE BCOMP_INDEX=? AND RESULT_DATE=? AND RUN_ID=? AND PATTERN_ID=?",
                    (rs,n)->rs.getLong(1),index,date,version,patternId);
                if(counts.isEmpty()) throw ApiException.notFound("PATTERN_NOT_FOUND","该字段组合不存在或结果已更新");
                total=counts.get(0);
            } else total=switch(type) { case "2" -> summary.destinationSamples();case "3" -> summary.originSamples();case "5" -> summary.duplicateSamples();default -> summary.differentSamples(); };
            String sql="SELECT COMP_INDEX_STR,DETAIL_JSON,SAMPLE_NO FROM TSS_BCOMP_DTL_NEW WHERE BCOMP_INDEX=? AND RESULT_DATE=? AND LINE_RESULT=?"
                +(patternId==null?"":" AND PATTERN_ID=?")+(afterDiffNo==null?"":" AND SAMPLE_NO>?")+" ORDER BY SAMPLE_NO";
            var pageSql=afterDiffNo==null && page>0 ? dialect.page(sql,Math.multiplyExact(page,size),size) : dialect.limit(sql,size);
            RowMapper<Sample> mapper=(rs,n)->{
                try { return new Sample(rs.getString(1),json.readTree(rs.getString(2)),rs.getLong(3)); }
                catch(java.io.IOException e){ throw new java.sql.SQLException("差异样本格式错误",e); }
            };
            var pageParams=new ArrayList<Object>();pageParams.add(index);pageParams.add(date);pageParams.add(type);
            if(patternId!=null) pageParams.add(patternId);
            if(afterDiffNo!=null) pageParams.add(afterDiffNo);
            pageParams.addAll(pageSql.parameters());
            List<Sample> rows=jdbc.query(pageSql.sql(),mapper,pageParams.toArray());
            return new Samples(summary,rows,page,size,total);
        });
    }
    void writeDuplicates(DailyResultSummary summary,String filter,long expected,DuplicateKeyWorkbook workbook) {
        exportTransaction.executeWithoutResult(tx->{
            // A repeatable read ties the ordinary detail rows to this header without locking out the next publication.
            var header=find(summary.bcompIndex(),summary.resultDate(),false);
            requireVersion(header,summary.runId());requireUnexpired(header);
            if(header.archivePublished() || archives.exists(header.runId())) {
                archives.writeDuplicates(header,filter,expected,workbook);
            } else {
                long count=DuplicateKeys.daily(jdbc,dialect,json,header.bcompIndex(),header.resultDate()).writeMembers(header,workbook);
                if(count!=expected)throw ApiException.conflict("RESULT_EXPORT_FAILED","重复样本条数与当前结果版本不一致");
            }
        });
    }

    DuplicateKeys.Groups duplicateGroups(long index,String date,String run,String requested,long page,int size) {
        String filter=dailyFilter(index,date,run,requested);
        return transaction.execute(tx->{
            var summary=find(index,date,true);requireVersion(summary,run);
            if(hasArchiveForFilter(summary,filter))return archives.duplicateGroups(run,filter,"remaining",page,size);
            if(samplesExpired(summary))return new DuplicateKeys.Groups(List.of(),page,size,0,null);
            return DuplicateKeys.daily(jdbc,dialect,json,index,date).groups(page,size);
        });
    }

    DuplicateKeys.Detail duplicateDetail(long index,String date,String run,String requested,long ref,long originPage,long destinationPage,int size) {
        String filter=dailyFilter(index,date,run,requested);
        return transaction.execute(tx->{
            var summary=find(index,date,true);requireVersion(summary,run);
            if(hasArchiveForFilter(summary,filter))return archives.duplicateDetail(run,filter,"remaining",ref,originPage,destinationPage,size);
            requireUnexpired(summary);
            return DuplicateKeys.daily(jdbc,dialect,json,index,date).detail(ref,originPage,destinationPage,size);
        });
    }

    record QueryRun(DailyResultSummary summary,RecordQuerySnapshot context) {}
    record QueryData(RecordQuerySnapshot context,RecordQuerySnapshot.Sample sample,List<QueryTarget> targets) {}
    record QueryTarget(boolean origin,Long databaseId,String databaseName,Database database) {
        String side() { return origin ? "origin" : "destination"; }
    }

    QueryRun queryRun(long index,String date,String version) {
        var rows=jdbc.query("SELECT * FROM TSS_BCOMP_RESULT_NEW WHERE BCOMP_INDEX=? AND RESULT_DATE=?",
            (rs,n)->new QueryRun(MAPPER.mapRow(rs,n),RecordQuerySnapshot.parse(json,rs.getString("QUERY_CONTEXT_JSON"))),index,date);
        if (rows.isEmpty()) throw ApiException.notFound("RESULT_NOT_FOUND","该核对日期尚无成功发布的结果");
        var row=rows.get(0);
        requireVersion(row.summary(),version);
        if(row.summary().archivePublished() || archives.exists(version))return archives.queryRun(version);
        return new QueryRun(effectiveSummary(row.summary()),row.context());
    }

    void requireCurrentQueryRun(long index,String date,String version) {
        var summary=find(index,date,false);
        requireVersion(summary,version);
        requireUnexpired(summary);
        if(summary.archivePublished() || archives.exists(version))archives.requireArchive(version);
    }

    QueryData recordQueryData(long index,String date,String version,String type,long sampleNo) {
        return recordQueryData(index,date,version,type,sampleNo,null);
    }

    QueryData recordQueryData(long index,String date,String version,String type,long sampleNo,String filterId) {
        return recordQueryTransaction.execute(status->{
            var current=find(index,date,false);requireVersion(current,version);
            if(current.archivePublished() || archives.exists(version))return archives.recordQueryData(version,type,sampleNo,filterId);
            if(filterId!=null)throw ApiException.notFound("FILTER_NOT_FOUND","该结果没有对应的过滤版本");
            var run=queryRun(index,date,version);
            requireUnexpired(run.summary());
            if (run.context()==null)
                throw ApiException.unprocessable("KEY_LOOKUP_UNAVAILABLE",RecordQuerySnapshot.unavailableReason(),null);
            var rows=jdbc.query("""
                SELECT DETAIL_JSON FROM TSS_BCOMP_DTL_NEW
                WHERE BCOMP_INDEX=? AND RESULT_DATE=? AND LINE_RESULT=? AND SAMPLE_NO=?
                """,(rs,n)->rs.getString(1),index,date,type,sampleNo);
            if (rows.isEmpty()) throw ApiException.notFound("SAMPLE_NOT_FOUND","此样本不存在或已过期");
            var sample=run.context().sample(json,rows.get(0));
            var summary=run.summary();
            var targets=new ArrayList<QueryTarget>(2);
            if (!"2".equals(type)) targets.add(queryTarget(jdbc,true,summary.originDatabaseId(),summary.originDatabaseName()));
            if (!"3".equals(type)) targets.add(queryTarget(jdbc,false,summary.destinationDatabaseId(),summary.destinationDatabaseName()));
            return new QueryData(run.context(),sample,List.copyOf(targets));
        });
    }

    private void requireUnexpired(DailyResultSummary summary) {
        if (samplesExpired(summary)) throw ApiException.conflict("RESULT_EXPIRED","此结果的差异样本已过期");
    }

    static QueryTarget queryTarget(JdbcTemplate jdbc,boolean origin,Long databaseId,String databaseName) {
        if (databaseId==null) return new QueryTarget(origin,null,databaseName,null);
        var records=jdbc.query("""
            SELECT DATABASE_URL,DATABASE_USER,DATABASE_PASSWORD,DATABASE_DRIVER,DATABASE_ENCRYPTION,DATABASE_GENERATERKEY
            FROM TSS_BCOMP_DATABASE_CONFIG_NEW WHERE DATABASE_ID=?
            """,(rs,n)->new Database(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),rs.getString(6)),
            databaseId);
        return new QueryTarget(origin,databaseId,databaseName,records.isEmpty()?null:records.get(0));
    }

    /** Only terminal or removed tasks release orphaned attempts; long-running jobs keep their staging rows. */
    public void removeFinishedStages() {
        String terminal=" NOT EXISTS (SELECT 1 FROM TSS_BCOMP_TASK_NEW t"
            +" WHERE t.BCOMP_INDEX=TSS_BCOMP_FULL_RUN_NEW.BCOMP_INDEX AND t.TASK_BUSI_DATE=TSS_BCOMP_FULL_RUN_NEW.TASK_BUSI_DATE"
            +" AND t.TASK_BATCH=TSS_BCOMP_FULL_RUN_NEW.TASK_BATCH AND t.BCOMP_TIME_NODE=TSS_BCOMP_FULL_RUN_NEW.TIME_NODE AND t.TASK_STATE='2')";
        var candidates=dialect.limit("SELECT RUN_ID FROM TSS_BCOMP_FULL_RUN_NEW WHERE"+terminal+" ORDER BY CREATED_AT",100);
        for(String run:maintenance.queryForList(candidates.sql(),String.class,candidates.parameters().toArray())) {
            maintenance.execute("DELETE FROM TSS_BCOMP_FULL_RUN_NEW WHERE RUN_ID=? AND"+terminal,
                (PreparedStatementCallback<Void>)ps->{ ps.setString(1,run);ps.execute();return null; });
        }
    }

    public long expireLegacy(String cutoff) {
        return transaction.execute(status->LegacyDifferenceRetention.clean(maintenance,cutoff));
    }

    /** Lock/recheck each bounded publication, sharing publisher lock order on the summary row. */
    public int expire(String cutoff) {
        var candidateSql=dialect.limit("SELECT BCOMP_INDEX,RESULT_DATE FROM TSS_BCOMP_RESULT_NEW WHERE DETAILS_EXPIRED='0' AND PUBLISHED_AT<? AND NOT EXISTS (SELECT 1 FROM TSS_BCOMP_FULL_ARCHIVE_NEW a WHERE a.RUN_ID=TSS_BCOMP_RESULT_NEW.RUN_ID) ORDER BY PUBLISHED_AT",100);
        var candidateParams=new ArrayList<Object>();candidateParams.add(cutoff);candidateParams.addAll(candidateSql.parameters());
        var candidates=maintenance.query(candidateSql.sql(),
            (rs,n)->Map.entry(rs.getLong(1),rs.getString(2)),candidateParams.toArray());
        int expired=0;
        for(var candidate:candidates) {
            Boolean changed=transaction.execute(status->{
                var locked=maintenance.query("SELECT * FROM TSS_BCOMP_RESULT_NEW WHERE BCOMP_INDEX=? AND RESULT_DATE=? FOR UPDATE",
                    MAPPER,candidate.getKey(),candidate.getValue());
                // Import cleanup may have removed a candidate after the outer selection.
                if(locked.isEmpty()) return false;
                var summary=locked.get(0);
                if("1".equals(summary.detailsExpired()) || summary.publishedAt().compareTo(cutoff)>=0 || maintenance.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_FULL_ARCHIVE_NEW WHERE RUN_ID=?",Long.class,summary.runId())>0) return false;
                maintenance.execute("DELETE FROM TSS_BCOMP_DTL_NEW WHERE BCOMP_INDEX=? AND RESULT_DATE=?",
                    (PreparedStatementCallback<Void>)ps->{
                        ps.setLong(1,candidate.getKey());ps.setString(2,candidate.getValue());
                        ps.execute();return null;
                    });
                maintenance.update("UPDATE TSS_BCOMP_FIELD_DIFF_NEW SET SAMPLE_COUNT=0 WHERE BCOMP_INDEX=? AND RESULT_DATE=?",candidate.getKey(),candidate.getValue());
                maintenance.update("UPDATE TSS_BCOMP_RESULT_NEW SET DETAILS_EXPIRED='1',ORIGIN_SAMPLES=0,DESTINATION_SAMPLES=0,DIFFERENT_SAMPLES=0,DUPLICATE_SAMPLES=0 WHERE BCOMP_INDEX=? AND RESULT_DATE=?",candidate.getKey(),candidate.getValue());
                return true;
            });
            if(Boolean.TRUE.equals(changed)) expired++;
        }
        return expired;
    }
}
