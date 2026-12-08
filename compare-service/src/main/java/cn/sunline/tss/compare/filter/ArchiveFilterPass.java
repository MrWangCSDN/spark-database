package cn.sunline.tss.compare.filter;

import cn.sunline.tss.compare.api.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;

import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** All reads are keyset-paged in the transaction holding the archive header. Only a bounded page of records and patterns is retained. */
final class ArchiveFilterPass {
    private static final Logger log=LoggerFactory.getLogger(ArchiveFilterPass.class);
    private static final int PAGE = 128;
    private static final int MIN_PARALLEL_ROWS = 16;
    private static final String ROW_ERROR = "ARCHIVE_ROW_INVALID";
    private static final String CONTEXT_ERROR = "ARCHIVE_CONTEXT_UNAVAILABLE";
    record Compiled(FilterRule rule, FilterExpression condition, Set<String> targets) {}
    private record Raw(long number,String type,String origin,String destination,String fields) {}
    private record Pattern(String fields,String id) {}
    private record ComputedRow(int type, boolean excluded, Set<String> fields, Pattern pattern,
                               Object[] detail, List<Object[]> hits) {}
    private static final class PageBatch {
        final List<Object[]> details = new ArrayList<>();
        final List<Object[]> hits = new ArrayList<>();
        final Map<Pattern,Long> patterns = new LinkedHashMap<>();
    }

    private final FilterStore store;
    private final String archiveId, recordTable, filterId;
    private final List<FilterExpression.Field> fields;
    private final Set<String> knownFields;
    private final List<Compiled> rules;
    final Map<String,Long> fieldCounts = new TreeMap<>();
    final long[] original = new long[6], remaining = new long[6];
    long hitRows, excludedRows;
    private long processedRows, readNanos, computeNanos, writeNanos;

    ArchiveFilterPass(FilterStore store,String archiveId,String recordTable,String filterId,String context,List<FilterRule> snapshots) {
        this.store=store;
        this.archiveId=archiveId;
        this.recordTable=recordTable;
        this.filterId=filterId;
        this.fields=readFields(store,context);
        this.knownFields=new HashSet<>();
        fields.forEach(f->knownFields.add(f.name()));
        this.rules=snapshots.stream().map(r->new Compiled(r,FilterExpression.compile(r.conditionSql(),fields),
            DifferenceRules.resolve(r.fields(),fields,"FILTER_EXPRESSION_INVALID"))).toList();
    }

    private static List<FilterExpression.Field> readFields(FilterStore store,String context) {
        JsonNode node=store.tree(context,CONTEXT_ERROR), fields=node.path("fields");
        JsonNode version=node.path("version");
        if (!version.isIntegralNumber() || !version.canConvertToInt() || version.intValue()!=1 || !fields.isArray() || fields.isEmpty())
            throw FilterStore.corrupt(CONTEXT_ERROR);
        var names=new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        var result=new ArrayList<FilterExpression.Field>();
        for (JsonNode field:fields) {
            JsonNode name=field.path("name"), type=field.path("comparisonType");
            if (!name.isTextual() || name.textValue().isBlank() || !type.isTextual() || !names.add(name.textValue()))
                throw FilterStore.corrupt(CONTEXT_ERROR);
            result.add(new FilterExpression.Field(name.textValue(),type.textValue()));
        }
        return List.copyOf(result);
    }

    void execute() {
        long started=System.nanoTime();
        log.info("fullSample runId={} phase=FILTER_SCAN state=START filterId={} table={} ruleCount={} {}",
            archiveId,filterId,recordTable,rules.size(),timings(started));
        ExecutorService workers=createWorkers();
        try {
            scan(started,workers);
            log.info("fullSample runId={} phase=FILTER_SCAN state=DONE filterId={} processedRows={} excludedRows={} {}",
                archiveId,filterId,processedRows,excludedRows,timings(started));
        } catch(RuntimeException failure) {
            Throwable cause=failure instanceof DataAccessException db ? db.getMostSpecificCause() : failure;
            String state=cause instanceof SQLException sql ? sql.getSQLState() : null;
            log.warn("fullSample runId={} phase=FILTER_SCAN state=FAILED filterId={} processedRows={} {} diagnostic={} sqlState={}",
                archiveId,filterId,processedRows,timings(started),failure instanceof ApiException api ? api.code() : cause.getClass().getSimpleName(),
                state!=null && state.matches("[A-Z0-9]{5}") ? state : "-");
            throw failure;
        } finally {
            stopWorkers(workers);
        }
    }

    private String timings(long started) {
        return "elapsedMs="+TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started)
            +" readMs="+TimeUnit.NANOSECONDS.toMillis(readNanos)+" computeMs="+TimeUnit.NANOSECONDS.toMillis(computeNanos)
            +" writeMs="+TimeUnit.NANOSECONDS.toMillis(writeNanos)+" rowThreads="+store.rowThreads;
    }

    private ExecutorService createWorkers() {
        if (store.rowThreads==1) return null;
        var factory=new CustomizableThreadFactory("bcomp-filter-row-");
        factory.setDaemon(true);
        int limit=Math.min(store.rowThreads,PAGE);
        return new ThreadPoolExecutor(limit,limit,0L,TimeUnit.SECONDS,new ArrayBlockingQueue<>(limit),factory);
    }

    private static void stopWorkers(ExecutorService workers) {
        if (workers==null) return;
        workers.shutdownNow();
        boolean interrupted=false;
        while (!workers.isTerminated()) {
            try { workers.awaitTermination(1,TimeUnit.SECONDS); }
            catch (InterruptedException cancelled) { interrupted=true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private void scan(long started,ExecutorService workers) {
        var page=store.dialect.limit("""
            SELECT DIFF_NO,LINE_RESULT,ORIGIN_ROW_JSON,DESTINATION_ROW_JSON,FIELDS_JSON FROM %s
            WHERE RUN_ID=? AND DIFF_NO>? ORDER BY DIFF_NO
            """.formatted(recordTable),PAGE);
        long after=0,lastProgress=started;
        while (true) {
            ensureActive();
            List<Raw> rows;
            long phase=System.nanoTime();
            try {
                rows=store.jdbc.query(page.sql(),(rs,n)->new Raw(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5)),
                    archiveId,after,page.parameters().get(0));
                ensureActive();
            } finally { readNanos+=System.nanoTime()-phase; }
            if (rows.isEmpty()) return;
            var batch=new PageBatch();
            phase=System.nanoTime();
            try { computePage(rows,workers,batch); }
            finally { computeNanos+=System.nanoTime()-phase; }
            phase=System.nanoTime();
            try {
                ensureActive();
                writePage(batch);
                ensureActive();
            } finally { writeNanos+=System.nanoTime()-phase; }
            processedRows+=rows.size();
            long now=System.nanoTime();
            if(now-lastProgress>=TimeUnit.MINUTES.toNanos(1)) {
                log.info("fullSample runId={} phase=FILTER_SCAN state=PROGRESS filterId={} processedRows={} {}",
                    archiveId,filterId,processedRows,timings(started));
                lastProgress=now;
            }
            if (rows.size()<PAGE) return;
            after=rows.get(rows.size()-1).number();
        }
    }

    private void writePage(PageBatch batch) {
        store.jdbc.batchUpdate("""
            INSERT INTO TSS_BCOMP_FILTER_DETAIL_NEW(FILTER_ID,DIFF_NO,LINE_RESULT,EXCLUDED_FLAG,REMAINING_FIELDS_JSON,REMAINING_PATTERN_ID)
            VALUES(?,?,?,?,?,?)
            """,batch.details);
        if (!batch.hits.isEmpty()) store.jdbc.batchUpdate("""
            INSERT INTO TSS_BCOMP_FILTER_HIT_NEW(FILTER_ID,DIFF_NO,RULE_ID,FIELDS_JSON) VALUES(?,?,?,?)
            """,batch.hits);
        for (var entry:batch.patterns.entrySet()) addPattern(entry.getKey(),entry.getValue());
    }

    private void computePage(List<Raw> rows,ExecutorService workers,PageBatch batch) {
        if (workers==null || rows.size()<MIN_PARALLEL_ROWS) {
            for (Raw raw:rows) merge(compute(raw),batch);
            return;
        }
        int chunkSize=1+(rows.size()-1)/store.rowThreads;
        var completions=new ExecutorCompletionService<Void>(workers);
        var results=new ComputedRow[rows.size()];
        int submitted=0;
        for (int start=0;start<rows.size();start+=chunkSize) {
            int from=start, end=Math.min(start+chunkSize,rows.size());
            completions.submit(()->{
                for (int i=from;i<end;i++) results[i]=compute(rows.get(i));
                return null;
            });
            submitted++;
        }
        try {
            // Observe failures immediately; successful gets publish each disjoint slice to the transaction thread.
            for (int i=0;i<submitted;i++) completions.take().get();
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            throw interrupted(cancelled);
        } catch (ExecutionException failed) {
            Throwable cause=failed.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw new IllegalStateException(cause);
        }
        for (ComputedRow result:results) merge(result,batch);
    }

    private static void ensureActive() {
        if (Thread.currentThread().isInterrupted()) throw interrupted(null);
    }

    private static ApiException interrupted(InterruptedException cause) {
        return ApiException.internal("FILTER_STORAGE_FAILED","差异统计已中断，请重试",cause);
    }

    private void merge(ComputedRow row,PageBatch batch) {
        batch.details.add(row.detail());
        batch.hits.addAll(row.hits());
        original[row.type()]++;
        if (row.excluded()) excludedRows++;
        else remaining[row.type()]++;
        if (!row.hits().isEmpty()) hitRows++;
        if (row.pattern()!=null) {
            for (String field:row.fields()) fieldCounts.merge(field,1L,Long::sum);
            batch.patterns.merge(row.pattern(),1L,Long::sum);
        }
    }

    private ComputedRow compute(Raw raw) {
        ensureActive();
        int type=switch(raw.type()) { case "2" -> 2; case "3" -> 3; case "4" -> 4; case "5" -> 5; default -> throw FilterStore.corrupt(ROW_ERROR); };
        if (type==5 && (raw.origin()==null)==(raw.destination()==null)) throw FilterStore.corrupt(ROW_ERROR);
        var origin=values(raw.origin(),type==5 ? raw.origin()!=null : type!=2);
        var destination=values(raw.destination(),type==5 ? raw.destination()!=null : type!=3);
        var row=new FilterExpression.Row(origin,destination,type);
        var originals=new TreeSet<>(store.strings(raw.fields(),false,ROW_ERROR));
        if ((type==4)==originals.isEmpty() || !knownFields.containsAll(originals)) throw FilterStore.corrupt(ROW_ERROR);
        var kept=new TreeSet<>(originals);
        boolean rowHit=false;
        var hits=new ArrayList<Object[]>();
        for (Compiled rule:rules) {
            ensureActive();
            boolean whole=rule.rule().action().equals("ROW");
            var affected=new TreeSet<String>();
            if (!whole) {
                if (type!=4) continue;
                affected.addAll(rule.targets());
                affected.retainAll(originals);
                if (affected.isEmpty()) continue;
            }
            if (!rule.condition().matches(row)) continue;
            if (whole) rowHit=true;
            else kept.removeAll(affected);
            hits.add(new Object[]{filterId,raw.number(),rule.rule().ruleId(),store.encode(affected)});
        }
        boolean excluded=rowHit || (type==4 && kept.isEmpty());
        if (excluded) kept.clear();
        String encoded=store.encode(kept);
        Pattern pattern=kept.isEmpty()?null:new Pattern(encoded,FilterStore.hash(encoded));
        Object[] detail={filterId,raw.number(),raw.type(),excluded?"1":"0",encoded,pattern==null?null:pattern.id()};
        return new ComputedRow(type,excluded,kept,pattern,detail,hits);
    }

    private List<String> values(String data,boolean expected) {
        if (expected!=(data!=null)) throw FilterStore.corrupt(ROW_ERROR);
        if (!expected) return null;
        List<String> values=store.strings(data,true,ROW_ERROR);
        if (values.size()!=fields.size()) throw FilterStore.corrupt(ROW_ERROR);
        return values;
    }

    private void addPattern(Pattern pattern,long increment) {
        // This transaction is the sole writer for this filterId on both metadata dialects.
        if (store.jdbc.update("""
            UPDATE TSS_BCOMP_FILTER_PATTERN_NEW SET DIFFERENT_COUNT=DIFFERENT_COUNT+? WHERE FILTER_ID=? AND PATTERN_ID=?
            """,increment,filterId,pattern.id())==0)
            store.jdbc.update("""
                INSERT INTO TSS_BCOMP_FILTER_PATTERN_NEW(FILTER_ID,PATTERN_ID,FIELDS_JSON,DIFFERENT_COUNT) VALUES(?,?,?,?)
                """,filterId,pattern.id(),pattern.fields(),increment);
    }
}
