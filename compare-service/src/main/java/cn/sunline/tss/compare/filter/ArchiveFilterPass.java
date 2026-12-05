package cn.sunline.tss.compare.filter;

import cn.sunline.tss.compare.api.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;

import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** All reads are keyset-paged in the transaction holding the archive header. Only a bounded page of records and patterns is retained. */
final class ArchiveFilterPass {
    private static final Logger log=LoggerFactory.getLogger(ArchiveFilterPass.class);
    private static final int PAGE = 128;
    private static final String ROW_ERROR = "ARCHIVE_ROW_INVALID";
    private static final String CONTEXT_ERROR = "ARCHIVE_CONTEXT_UNAVAILABLE";
    record Compiled(FilterRule rule, FilterExpression condition, Set<String> targets) {}
    private record Raw(long number,String type,String origin,String destination,String fields) {}
    private record Pattern(String fields,String id) {}
    private final FilterStore store;
    private final String archiveId, recordTable, filterId;
    private final List<FilterExpression.Field> fields;
    private final Set<String> knownFields;
    private final List<Compiled> rules;
    final Map<String,Long> fieldCounts = new TreeMap<>();
    final long[] original = new long[6], remaining = new long[6];
    long hitRows, excludedRows;
    private long processedRows;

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
        log.info("fullSample runId={} phase=FILTER_SCAN state=START filterId={} table={} ruleCount={}",
            archiveId,filterId,recordTable,rules.size());
        try {
            scan(started);
            log.info("fullSample runId={} phase=FILTER_SCAN state=DONE filterId={} processedRows={} excludedRows={} elapsedMs={}",
                archiveId,filterId,processedRows,excludedRows,TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started));
        } catch(RuntimeException failure) {
            Throwable cause=failure instanceof DataAccessException db ? db.getMostSpecificCause() : failure;
            String state=cause instanceof SQLException sql ? sql.getSQLState() : null;
            log.warn("fullSample runId={} phase=FILTER_SCAN state=FAILED filterId={} processedRows={} elapsedMs={} diagnostic={} sqlState={}",
                archiveId,filterId,processedRows,TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started),
                failure instanceof ApiException api ? api.code() : cause.getClass().getSimpleName(),
                state!=null && state.matches("[A-Z0-9]{5}") ? state : "-");
            throw failure;
        }
    }

    private void scan(long started) {
        var page=store.dialect.limit("""
            SELECT DIFF_NO,LINE_RESULT,ORIGIN_ROW_JSON,DESTINATION_ROW_JSON,FIELDS_JSON FROM %s
            WHERE RUN_ID=? AND DIFF_NO>? ORDER BY DIFF_NO
            """.formatted(recordTable),PAGE);
        long after=0,lastProgress=started;
        while (true) {
            List<Raw> rows=store.jdbc.query(page.sql(),(rs,n)->new Raw(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5)),
                archiveId,after,page.parameters().get(0));
            if (rows.isEmpty()) return;
            var detail=new ArrayList<Object[]>();
            var hits=new ArrayList<Object[]>();
            var patterns=new HashMap<Pattern,Long>();
            for (Raw raw:rows) apply(raw,detail,hits,patterns);
            store.jdbc.batchUpdate("""
                INSERT INTO TSS_BCOMP_FILTER_DETAIL_NEW(FILTER_ID,DIFF_NO,LINE_RESULT,EXCLUDED_FLAG,REMAINING_FIELDS_JSON,REMAINING_PATTERN_ID)
                VALUES(?,?,?,?,?,?)
                """,detail);
            if (!hits.isEmpty()) store.jdbc.batchUpdate("""
                INSERT INTO TSS_BCOMP_FILTER_HIT_NEW(FILTER_ID,DIFF_NO,RULE_ID,FIELDS_JSON) VALUES(?,?,?,?)
                """,hits);
            for (var entry:patterns.entrySet()) addPattern(entry.getKey(),entry.getValue());
            processedRows+=rows.size();
            long now=System.nanoTime();
            if(now-lastProgress>=TimeUnit.MINUTES.toNanos(1)) {
                log.info("fullSample runId={} phase=FILTER_SCAN state=PROGRESS filterId={} processedRows={} elapsedMs={}",
                    archiveId,filterId,processedRows,TimeUnit.NANOSECONDS.toMillis(now-started));
                lastProgress=now;
            }
            if (rows.size()<PAGE) return;
            after=rows.get(rows.size()-1).number();
        }
    }

    private void apply(Raw raw,List<Object[]> detail,List<Object[]> hits,Map<Pattern,Long> patterns) {
        int type=switch(raw.type()) { case "2" -> 2; case "3" -> 3; case "4" -> 4; case "5" -> 5; default -> throw FilterStore.corrupt(ROW_ERROR); };
        if (type==5 && (raw.origin()==null)==(raw.destination()==null)) throw FilterStore.corrupt(ROW_ERROR);
        var origin=values(raw.origin(),type==5 ? raw.origin()!=null : type!=2);
        var destination=values(raw.destination(),type==5 ? raw.destination()!=null : type!=3);
        var row=new FilterExpression.Row(origin,destination,type);
        var originals=new TreeSet<>(store.strings(raw.fields(),false,ROW_ERROR));
        if ((type==4)==originals.isEmpty() || !knownFields.containsAll(originals)) throw FilterStore.corrupt(ROW_ERROR);
        var kept=new TreeSet<>(originals);
        boolean rowHit=false, anyHit=false;
        for (Compiled rule:rules) {
            boolean whole=rule.rule().action().equals("ROW");
            var affected=new TreeSet<String>();
            if (!whole) {
                if (type!=4) continue;
                affected.addAll(rule.targets());
                affected.retainAll(originals);
                if (affected.isEmpty()) continue;
            }
            if (!rule.condition().matches(row)) continue;
            anyHit=true;
            if (whole) rowHit=true;
            else kept.removeAll(affected);
            hits.add(new Object[]{filterId,raw.number(),rule.rule().ruleId(),store.encode(affected)});
        }
        boolean excluded=rowHit || (type==4 && kept.isEmpty());
        if (excluded) { excludedRows++; kept.clear(); }
        else remaining[type]++;
        original[type]++;
        if (anyHit) hitRows++;
        String encoded=store.encode(kept);
        String patternId=null;
        if (!kept.isEmpty()) {
            for (String field:kept) fieldCounts.merge(field,1L,Long::sum);
            patternId=FilterStore.hash(encoded);
            patterns.merge(new Pattern(encoded,patternId),1L,Long::sum);
        }
        detail.add(new Object[]{filterId,raw.number(),raw.type(),excluded?"1":"0",encoded,patternId});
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
