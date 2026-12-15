package cn.sunline.tss.compare.filter;

import cn.sunline.tss.compare.api.ApiException;
import cn.sunline.tss.compare.storage.FullSampleTables;
import cn.sunline.tss.compare.api.PageResult;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.ConcurrentLruCache;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

@Service
public class SavedFilters {
    record Apply(String requestId,List<String> ruleIds) {}
    record Batch(String requestId,List<String> runIds,List<String> ruleIds) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record BatchItem(String runId,String status,String filterId,String errorCode,String message) {}
    record BatchResult(List<BatchItem> items,long completedCount,long skippedCount,long failedCount) {}
    private record Archive(long configuration,String context,String published,String latest,String recordTable,int storageVersion,boolean expired) {}
    private record Prior(String filterId,String hash) {}
    private record RequestIdentity(String externalId,String prefix) {
        static RequestIdentity of(String requestId) {
            return new RequestIdentity(requestId,"~"+FilterStore.hash(requestId).substring(0,30)+"~");
        }
        String key(String archive) { return prefix+FilterStore.hash(archive).substring(0,32); }
    }
    private record Persisted(String filterId,String runId,String created,String completed,String rules,String counts,
                             long originalOrigin,long originalDestination,long originalDifferent,
                             long remainingOrigin,long remainingDestination,long remainingDifferent,long hits,long excluded,long originalDuplicate,long remainingDuplicate) {}
    private record Pinned(Persisted row,String revision,boolean allowed) {}
    private static final String SUMMARY_COLUMNS="""
        FILTER_ID,ARCHIVE_RUN_ID,CREATED_AT,COMPLETED_AT,RULES_JSON,FIELD_COUNTS_JSON,
        ORIGINAL_ONLY_ORIGIN_COUNT,ORIGINAL_ONLY_DESTINATION_COUNT,ORIGINAL_DIFFERENT_COUNT,
        REMAINING_ONLY_ORIGIN_COUNT,REMAINING_ONLY_DESTINATION_COUNT,REMAINING_DIFFERENT_COUNT,HIT_ROW_COUNT,EXCLUDED_ROW_COUNT,
        ORIGINAL_DUPLICATE_COUNT,REMAINING_DUPLICATE_COUNT
        """;
    private static final String COMPLETED_FILTER=" FROM TSS_BCOMP_FILTER_RUN_NEW WHERE FILTER_ID=? AND STATE='COMPLETE'";
    private static final String FULL_MODE_COUNT="SELECT COUNT(*) FROM TSS_BCOMP_CONF_NEW WHERE BCOMP_INDEX=? AND BCOMP_TYPE='2' AND BCOMP_SAMPLE_LIMIT=-1";
    private static final Pattern REQUEST = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
    private final FilterStore store;
    private final DifferenceRules rules;
    // A completed filter ID is immutable. Always revalidate its header and archive before accessing totals.
    private final ConcurrentLruCache<String,Map<String,Long>> hitCounts=new ConcurrentLruCache<>(128,this::readHitCounts);

    SavedFilters(FilterStore store,DifferenceRules rules) { this.store=store; this.rules=rules; }

    public static SavedFilters forDataSource(javax.sql.DataSource source,cn.sunline.tss.compare.metadata.MetadataSqlDialect dialect,java.time.Clock clock) {
        var store=new FilterStore(source,dialect,clock);
        store.jdbc.setQueryTimeout(30);
        return new SavedFilters(store,new DifferenceRules(store));
    }

    private record Selection(Archive archive,boolean allowed,List<FilterRule> rules,String revision) {}

    private Selection selection(String runId,boolean original) {
        return store.reads.execute(tx->{
            Archive archive=archive(runId,false);
            boolean allowed=archive.storageVersion()==1 && fullMode(archive.configuration());
            List<FilterRule> selected=List.of();
            if(allowed && !original) {
                var ids=store.jdbc.queryForList("""
                    SELECT r.RULE_ID FROM TSS_BCOMP_FILTER_RULE_NEW r JOIN TSS_BCOMP_FILTER_BIND_NEW b ON r.RULE_ID=b.RULE_ID
                    WHERE b.BCOMP_INDEX=? AND r.ENABLED='1' ORDER BY r.RULE_ID
                    """,String.class,archive.configuration());
                selected=rules.snapshot(ids);
            }
            String revision=FilterStore.hash(store.encode(List.of("fd-v1",runId,allowed,selected)));
            return new Selection(archive,allowed,selected,revision);
        });
    }

    public boolean isCurrentRevision(String runId,boolean original,String revision) {return selection(runId,original).revision().equals(revision);}

    private boolean fullMode(long configuration) {
        return store.jdbc.queryForObject(FULL_MODE_COUNT,Long.class,configuration)>0;
    }

    public CurrentDifferenceView current(String runId,boolean original) {
        String table=null;
        boolean allowed=false;
        try {
            for(int attempt=0;attempt<2;attempt++) {
                var selected=selection(runId,original);
                var archive=selected.archive();
                table=archive.recordTable();
                allowed=selected.allowed();
                if(archive.storageVersion()!=1)
                    return CurrentDifferenceView.unsupported(runId,table,"历史共享归档不支持专表实时统计，可查看原始明细或已保存的过滤版本");
                // User request IDs cannot contain !, and batch-derived IDs start with ~.
                String key="!"+selected.revision().substring(0,63);
                var summary=store.reads.execute(tx->cached(runId,key,selected.revision()));
                if(summary==null) summary=FilterBuildScheduler.await(store.builds.submit(runId,()->store.tx.execute(tx->{
                    Archive locked=archive(runId,true);
                    var prior=cached(runId,key,selected.revision());
                    return prior!=null ? prior : materialize(runId,locked,key,selected.revision(),selected.rules(),false);
                })));
                // A rule edit may commit while the FD scan is running. Validate in a fresh MVCC snapshot.
                if(isCurrentRevision(runId,original,selected.revision()))
                    return new CurrentDifferenceView("READY",runId,table,allowed,allowed?null:"当前配置未开启全量保存，仅显示原始专表差异",null,selected.revision(),summary);
            }
            throw ApiException.conflict("FILTER_REVISION_CHANGED","忽略规则已更新，请刷新后重试");
        } catch(ApiException error) {
            if(error.status()==HttpStatus.NOT_FOUND || error.status()==HttpStatus.GONE || error.status()==HttpStatus.SERVICE_UNAVAILABLE) throw error;
            return CurrentDifferenceView.failed(runId,table,allowed,error);
        } catch(DataAccessException error) {
            return CurrentDifferenceView.failed(runId,table,allowed,ApiException.internal("FILTER_STORAGE_FAILED","无法读取全量差异专表或过滤版本",error));
        }
    }

    private FilterSummary cached(String runId,String key,String hash) {
        Prior prior=prior(key,null,runId);
        return prior==null?null:replay(prior,hash);
    }

    private static ApiException invalid() { return ApiException.badRequest("INVALID_FILTER_REQUEST","过滤请求标识或选择列表无效"); }
    private static ApiException missing() { return ApiException.notFound("FILTER_NOT_FOUND","过滤版本不存在"); }
    private static ApiException conflict() { return ApiException.conflict("FILTER_REQUEST_CONFLICT","请求标识已用于其他过滤内容"); }
    private static void request(String id) { if (id==null || !REQUEST.matcher(id).matches()) throw invalid(); }
    private static List<String> ids(List<String> input) {
        if (input==null || input.isEmpty()) throw invalid();
        var selected=new LinkedHashSet<String>();
        for (String id:input) {
            if (id==null || id.isBlank() || id.length()>36 || !selected.add(id)) throw invalid();
        }
        return List.copyOf(selected);
    }

    FilterSummary apply(String runId,Apply input) {
        if (input==null) throw invalid();
        request(input.requestId());
        var selected=ids(input.ruleIds()).stream().sorted().toList();
        String hash=FilterStore.hash(store.encode(List.of(runId,selected)));
        return FilterBuildScheduler.await(publish(runId,input.requestId(),hash,selected,null));
    }

    BatchResult batch(Batch input) {
        if (input==null) throw invalid();
        request(input.requestId());
        List<String> archives=ids(input.runIds()), selected=ids(input.ruleIds()).stream().sorted().toList();
        String hash=FilterStore.hash(store.encode(List.of(archives.stream().sorted().toList(),selected)));
        RequestIdentity identity=RequestIdentity.of(input.requestId());
        isFirstVersion(identity,hash);
        var builds=archives.stream().map(run->publish(run,identity.key(run),hash,selected,identity)).toList();
        List<BatchItem> items=new ArrayList<>();
        long completed=0,skipped=0,failed=0;
        for (int i=0;i<archives.size();i++) {
            String archive=archives.get(i);
            try {
                FilterSummary summary=FilterBuildScheduler.await(builds.get(i));
                if (summary==null) {skipped++; items.add(new BatchItem(archive,"SKIPPED",null,null,"没有适用规则"));}
                else {
                    completed++;
                    long invalid=summary.rules().stream().filter(rule->rule.invalidReason()!=null).count();
                    String message=invalid==0 ? null : invalid==summary.rules().size()
                        ? "全部 "+invalid+" 条规则失效，已保留原始差异" : "已跳过 "+invalid+" 条失效规则";
                    items.add(new BatchItem(archive,"COMPLETE",summary.filterId(),null,message));
                }
            } catch (ApiException e) {
                if (e.code().equals("FILTER_REQUEST_CONFLICT") || e.status()==HttpStatus.SERVICE_UNAVAILABLE) throw e;
                failed++;
                items.add(new BatchItem(archive,"FAILED",null,e.code(),e.getMessage()));
            } catch (DataAccessException e) {
                failed++;
                items.add(new BatchItem(archive,"FAILED",null,"FILTER_STORAGE_FAILED","过滤结果写入失败"));
            }
        }
        return new BatchResult(items,completed,skipped,failed);
    }

    private Archive archive(String runId,boolean lock) {
        // Only writers building a filter version need the frozen SQL and field context.
        String sql="SELECT BCOMP_INDEX,PUBLISHED_AT,LAST_FILTER_ID,RECORD_STORAGE_VERSION,DETAILS_EXPIRED"
            +(lock?",QUERY_CONTEXT_JSON":"")+" FROM TSS_BCOMP_FULL_ARCHIVE_NEW WHERE RUN_ID=?"+(lock?" FOR UPDATE":"");
        var rows=store.jdbc.query(sql,(rs,n)->new Archive(rs.getLong(1),lock?rs.getString("QUERY_CONTEXT_JSON"):null,
            rs.getString(2),rs.getString(3),FullSampleTables.recordTable(rs.getLong(1),rs.getInt(4)),rs.getInt(4),"1".equals(rs.getString(5))),runId);
        if (rows.isEmpty()) throw ApiException.notFound("ARCHIVE_NOT_FOUND","全量差异存档不存在");
        var archive=rows.get(0);
        if (archive.expired() || archive.published().compareTo(store.cutoff())<0) throw new ApiException(HttpStatus.GONE,"ARCHIVE_EXPIRED","全量差异存档已超过七天保留期");
        return archive;
    }

    private Prior prior(String key,RequestIdentity batch,String runId) {
        // The first successful item owns the external request key. Later batch items own per-archive keys.
        // A first item's key can identify its own replay only on its original archive.
        String externalKey=batch==null ? key : batch.externalId();
        return store.jdbc.query("""
            SELECT FILTER_ID,REQUEST_HASH FROM TSS_BCOMP_FILTER_RUN_NEW
            WHERE STATE='COMPLETE' AND (REQUEST_ID=? OR (REQUEST_ID=? AND ARCHIVE_RUN_ID=?))
            """,(rs,n)->new Prior(rs.getString(1),rs.getString(2)),key,externalKey,runId).stream().findFirst().orElse(null);
    }

    private FilterSummary replay(Prior previous,String hash) {
        if (!previous.hash().equals(hash)) throw conflict();
        return summary(previous.filterId());
    }

    private boolean isFirstVersion(RequestIdentity identity,String hash) {
        return isFirstVersion(identity,hash,null);
    }

    private boolean isFirstVersion(RequestIdentity identity,String hash,String excludeFilter) {
        String sql="SELECT DISTINCT REQUEST_HASH FROM TSS_BCOMP_FILTER_RUN_NEW WHERE (REQUEST_ID=? OR REQUEST_ID LIKE ?)";
        var args=new ArrayList<Object>();args.add(identity.externalId());args.add(identity.prefix()+"%");
        if(excludeFilter!=null) {sql+=" AND FILTER_ID<>?";args.add(excludeFilter);}
        var previous=store.jdbc.queryForList(
            sql,String.class,args.toArray());
        if (previous.stream().anyMatch(value->!value.equals(hash))) throw conflict();
        return previous.isEmpty();
    }

    private CompletableFuture<FilterSummary> publish(String runId,String key,String hash,List<String> selected,RequestIdentity batch) {
        try {
            var cached=store.reads.execute(tx->{
                Prior previous=prior(key,batch,runId);
                if(previous==null)return null;
                archive(runId,false);
                return replay(previous,hash);
            });
            if(cached!=null)return CompletableFuture.completedFuture(cached);
            return store.builds.submit(runId,()->writeVersion(runId,key,hash,selected,batch));
        } catch(RuntimeException error) {
            if(error instanceof ApiException api && api.status()==HttpStatus.SERVICE_UNAVAILABLE)throw api;
            return CompletableFuture.failedFuture(error);
        }
    }

    private FilterSummary writeVersion(String runId,String key,String hash,List<String> selected,RequestIdentity batch) {
        try {
            return store.tx.execute(tx->build(runId,key,hash,selected,batch));
        } catch (DuplicateKeyException duplicate) {
            // Inspect the committed winner in a fresh snapshot only after the failed writer has rolled back.
            FilterSummary winner=store.reads.execute(tx->{
                archive(runId,false);
                Prior previous=prior(key,batch,runId);
                if (previous!=null) return replay(previous,hash);
                RequestIdentity identity=batch==null ? RequestIdentity.of(key) : batch;
                if (!isFirstVersion(identity,hash) && batch!=null) return null;
                throw duplicate;
            });
            if (winner!=null) return winner;
            // A different archive won the first item of the same batch. Retry on a fresh write transaction.
            return store.tx.execute(tx->build(runId,key,hash,selected,batch));
        }
    }

    private FilterSummary build(String runId,String key,String hash,List<String> selected,RequestIdentity batch) {
        Archive archive=archive(runId,true);
        Prior previous=prior(key,batch,runId);
        if (previous!=null) return replay(previous,hash);
        RequestIdentity identity=batch==null ? RequestIdentity.of(key) : batch;
        boolean first=isFirstVersion(identity,hash);
        List<FilterRule> definitions=rules.snapshot(selected);
        if (batch==null && definitions.size()!=selected.size()) throw DifferenceRules.missing();
        var applicable=new ArrayList<FilterRule>();
        for (FilterRule rule:definitions) {
            if (!rule.configurationIds().contains(archive.configuration())) {
                if (batch!=null) continue;
                throw ApiException.unprocessable("FILTER_RULE_NOT_APPLICABLE","规则未绑定该归档配置",null);
            }
            if (!rule.enabled()) {
                if (batch!=null) continue;
                throw ApiException.unprocessable("FILTER_RULE_DISABLED","所选规则已停用",null);
            }
            applicable.add(rule);
        }
        if (applicable.isEmpty()) return null;
        if (archive.storageVersion()!=1 || !fullMode(archive.configuration())) {
            if(batch!=null)return null;
            throw DifferenceRules.requiresFull();
        }
        var result=materialize(runId,archive,key,hash,applicable,true);
        // Compete for the external ID only at publication. The usual winner is already visible by now.
        // If updates actually race, writeVersion rechecks the committed owner after rollback.
        if(batch!=null && first && isFirstVersion(batch,hash,result.filterId()))
            store.jdbc.update("UPDATE TSS_BCOMP_FILTER_RUN_NEW SET REQUEST_ID=? WHERE FILTER_ID=?",batch.externalId(),result.filterId());
        return result;
    }

    private FilterSummary materialize(String runId,Archive archive,String storedKey,String hash,List<FilterRule> applicable,boolean manual) {
        String filterId=UUID.randomUUID().toString();
        String created=store.now();
        ArchiveFilterPass pass=new ArchiveFilterPass(store,runId,archive.recordTable(),filterId,archive.context(),applicable);
        store.jdbc.update("""
            INSERT INTO TSS_BCOMP_FILTER_RUN_NEW(FILTER_ID,ARCHIVE_RUN_ID,REQUEST_ID,REQUEST_HASH,STATE,CREATED_AT,RULES_JSON,
            ORIGINAL_ONLY_ORIGIN_COUNT,ORIGINAL_ONLY_DESTINATION_COUNT,ORIGINAL_DIFFERENT_COUNT,FIELD_COUNTS_JSON)
            VALUES(?,?,?,?,'BUILDING',?,?,?,?,?,'{}')
            """,filterId,runId,storedKey,hash,created,store.encode(pass.frozenRules),0L,0L,0L);
        pass.execute();
        store.jdbc.update("""
            UPDATE TSS_BCOMP_FILTER_RUN_NEW SET STATE='COMPLETE',COMPLETED_AT=?,ORIGINAL_ONLY_ORIGIN_COUNT=?,ORIGINAL_ONLY_DESTINATION_COUNT=?,ORIGINAL_DIFFERENT_COUNT=?,REMAINING_ONLY_ORIGIN_COUNT=?,
            REMAINING_ONLY_DESTINATION_COUNT=?,REMAINING_DIFFERENT_COUNT=?,ORIGINAL_DUPLICATE_COUNT=?,REMAINING_DUPLICATE_COUNT=?,HIT_ROW_COUNT=?,EXCLUDED_ROW_COUNT=?,FIELD_COUNTS_JSON=?
            WHERE FILTER_ID=?
            """,store.now(),pass.original[3],pass.original[2],pass.original[4],pass.remaining[3],pass.remaining[2],pass.remaining[4],pass.original[5],pass.remaining[5],pass.hitRows,pass.excludedRows,store.encode(pass.fieldCounts),filterId);
        if(manual) store.jdbc.update("UPDATE TSS_BCOMP_FULL_ARCHIVE_NEW SET LAST_FILTER_ID=? WHERE RUN_ID=?",filterId,runId);
        return summary(filterId);
    }

    /** Called in the same read snapshot as the archive existence, expiry and storage checks. */
    public CurrentDifferenceView pinned(String runId,String table,long configuration,String filterId) {
        String sql="SELECT "+SUMMARY_COLUMNS+",REQUEST_ID,REQUEST_HASH,("+FULL_MODE_COUNT+") AS FULL_MODE_COUNT"
            +COMPLETED_FILTER+" AND ARCHIVE_RUN_ID=?";
        var rows=store.jdbc.query(sql,(rs,n)->new Pinned(persisted(rs),
            rs.getString("REQUEST_ID").startsWith("!")?rs.getString("REQUEST_HASH"):filterId,rs.getLong("FULL_MODE_COUNT")>0),
            configuration,filterId,runId);
        if(rows.isEmpty())throw missing();
        var pinned=rows.get(0);
        return new CurrentDifferenceView("READY",runId,table,pinned.allowed(),null,null,pinned.revision(),toSummary(pinned.row()));
    }

    FilterSummary latest(String runId) {
        return store.reads.execute(tx->{
            String filterId=archive(runId,false).latest();
            if (filterId==null) throw missing();
            return summary(filterId);
        });
    }

    FilterSummary get(String filterId) {
        return store.reads.execute(tx->{
            var ids=store.jdbc.queryForList("SELECT ARCHIVE_RUN_ID FROM TSS_BCOMP_FILTER_RUN_NEW WHERE FILTER_ID=? AND STATE='COMPLETE'",String.class,filterId);
            if (ids.isEmpty()) throw missing();
            archive(ids.get(0),false);
            return summary(filterId);
        });
    }

    PageResult<FilterSummary> list(String runId,int page,int size) {
        FilterStore.checkPage(page,size);
        return store.reads.execute(tx->versionPage(runId,page,size));
    }

    private PageResult<FilterSummary> versionPage(String runId,int page,int size) {
        archive(runId,false);
        String where=" FROM TSS_BCOMP_FILTER_RUN_NEW WHERE ARCHIVE_RUN_ID=? AND STATE='COMPLETE' AND REQUEST_ID NOT LIKE '!%'";
        long count=store.jdbc.queryForObject("SELECT COUNT(*)"+where,Long.class,runId);
        var query=store.dialect.page("SELECT FILTER_ID"+where+" ORDER BY CREATED_AT DESC,FILTER_ID",(long)page*size,size);
        var args=new ArrayList<Object>(); args.add(runId); args.addAll(query.parameters());
        return new PageResult<>(store.jdbc.queryForList(query.sql(),String.class,args.toArray()).stream().map(this::summary).toList(),page,size,count);
    }

    private FilterSummary summary(String id) {
        var rows=store.jdbc.query("SELECT "+SUMMARY_COLUMNS+COMPLETED_FILTER,(rs,n)->persisted(rs),id);
        if (rows.isEmpty()) throw missing();
        return toSummary(rows.get(0));
    }

    private FilterSummary toSummary(Persisted p) {
        List<FilterRule> frozen;
        Map<String,Long> counts;
        try {
            frozen=store.json.readValue(p.rules(),new TypeReference<>(){});
            counts=store.json.readValue(p.counts(),new TypeReference<>(){});
        } catch (JsonProcessingException e) { throw FilterStore.corrupt("ARCHIVE_ROW_INVALID"); }
        Map<String,Long> hits=p.hits()==0 || frozen.isEmpty() ? Map.of() : hitCounts.get(p.filterId());
        var ruleHits=frozen.stream().filter(r->r.invalidReason()==null)
            .map(r->new FilterSummary.RuleHit(r.ruleId(),r.name(),hits.getOrDefault(r.ruleId(),0L))).toList();
        return new FilterSummary(p.filterId(),p.runId(),"COMPLETE",p.created(),p.completed(),p.originalOrigin(),p.originalDestination(),p.originalDifferent(),
            p.remainingOrigin(),p.remainingDestination(),p.remainingDifferent(),p.originalDuplicate(),p.remainingDuplicate(),p.hits(),p.excluded(),counts,frozen,ruleHits);
    }

    private Map<String,Long> readHitCounts(String id) {
        var hits=new HashMap<String,Long>();
        store.jdbc.query("SELECT RULE_ID,COUNT(*) FROM TSS_BCOMP_FILTER_HIT_NEW WHERE FILTER_ID=? GROUP BY RULE_ID",
            rs->{ hits.put(rs.getString(1),rs.getLong(2)); },id);
        return Map.copyOf(hits);
    }
    private static Persisted persisted(ResultSet rs) throws SQLException {
        return new Persisted(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),rs.getString(6),
            rs.getLong(7),rs.getLong(8),rs.getLong(9),rs.getLong(10),rs.getLong(11),rs.getLong(12),rs.getLong(13),rs.getLong(14),rs.getLong(15),rs.getLong(16));
    }
}
