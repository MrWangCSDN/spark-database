package cn.sunline.tss.compare.filter;

import cn.sunline.tss.compare.api.ApiException;
import cn.sunline.tss.compare.metadata.MetadataDbType;
import cn.sunline.tss.compare.metadata.MetadataSqlDialect;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.*;

class ArchiveFilterParallelTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-01T04:00:00Z"), ZoneId.of("Asia/Shanghai"));
    private static final int GROUPS = 32;
    private static final String BOTH_FIELDS = "[\"memo\",\"Amount\"]";
    private static final String AMOUNT = "[\"Amount\"]";

    private final RuleApiTest fixture = new RuleApiTest();
    private final List<FilterStore> stores = new ArrayList<>();

    @AfterEach void closeStores() {
        stores.forEach(FilterStore::close);
    }

    private record Difference(String type, String origin, String destination, String fields) {}
    private static final List<Difference> ROWS = List.of(
        new Difference("4", "[\"2.01\",\"skip\"]", "[\"2.00\",\"other\"]", BOTH_FIELDS),
        new Difference("4", "[\"2.01\",\"keep\"]", "[\"2.00\",\"other\"]", BOTH_FIELDS),
        new Difference("4", "[\"4\",\"keep\"]", "[\"2\",\"other\"]", BOTH_FIELDS),
        new Difference("4", "[\"2.01\",null]", "[\"2.00\",null]", AMOUNT),
        new Difference("3", "[\"7\",null]", null, "[]"),
        new Difference("2", null, "[\"7\",null]", "[]"),
        new Difference("5", "[\"7\",null]", null, "[]"),
        new Difference("5", null, "[\"7\",null]", "[]"),
        new Difference("4", "[\"4\",null]", "[\"2\",null]", AMOUNT)
    );

    private List<String> prepare(MetadataDbType dialect) throws Exception {
        fixture.setup(dialect);
        fixture.jdbc.update("DELETE FROM TSS_BCOMP_FD_1 WHERE RUN_ID=?", fixture.runId);
        var batch = new ArrayList<Object[]>();
        for (int group = 0; group < GROUPS; group++) {
            for (Difference row : ROWS) {
                // A non-contiguous key must survive pagination and out-of-order worker completion.
                long number = 2L * (batch.size() + 1);
                batch.add(new Object[]{fixture.runId, number, row.type(), row.origin(), row.destination(), row.fields()});
            }
        }
        fixture.jdbc.batchUpdate("""
            INSERT INTO TSS_BCOMP_FD_1(RUN_ID,DIFF_NO,LINE_RESULT,ORIGIN_ROW_JSON,DESTINATION_ROW_JSON,FIELDS_JSON,DETAIL_JSON)
            VALUES(?,?,?,?,?,?,'{}')
            """, batch);
        return List.of(
            fixture.create("omit marked or origin-only records", "a.memo='skip' OR difference_type=3", "ROW", List.of()),
            fixture.create("ignore small amounts", "ABS(a.amount-b.amount)<=0.01", "FIELD", List.of("Amount"))
        );
    }

    private SavedFilters filters(MetadataDbType dialect, int workers) {
        var store = new FilterStore(fixture.jdbc.getDataSource(), MetadataSqlDialect.forType(dialect), CLOCK, workers, 1);
        stores.add(store);
        return new SavedFilters(store, new DifferenceRules(store));
    }

    private record Artifacts(List<Map<String,Object>> details, List<Map<String,Object>> hits, List<Map<String,Object>> patterns) {}

    private Artifacts artifacts(String filterId) {
        return new Artifacts(
            fixture.jdbc.queryForList("""
                SELECT DIFF_NO,LINE_RESULT,EXCLUDED_FLAG,REMAINING_FIELDS_JSON,REMAINING_PATTERN_ID
                FROM TSS_BCOMP_FILTER_DETAIL_NEW WHERE FILTER_ID=? ORDER BY DIFF_NO
                """, filterId),
            fixture.jdbc.queryForList("""
                SELECT DIFF_NO,RULE_ID,FIELDS_JSON FROM TSS_BCOMP_FILTER_HIT_NEW
                WHERE FILTER_ID=? ORDER BY DIFF_NO,RULE_ID
                """, filterId),
            fixture.jdbc.queryForList("""
                SELECT PATTERN_ID,FIELDS_JSON,DIFFERENT_COUNT FROM TSS_BCOMP_FILTER_PATTERN_NEW
                WHERE FILTER_ID=? ORDER BY PATTERN_ID
                """, filterId)
        );
    }

    private void verifyTotals(FilterSummary summary, List<String> rules) {
        assertThat(summary.originalOnlyOriginCount()).isEqualTo(GROUPS);
        assertThat(summary.originalOnlyDestinationCount()).isEqualTo(GROUPS);
        assertThat(summary.originalDuplicateCount()).isEqualTo(2L * GROUPS);
        assertThat(summary.originalDifferentCount()).isEqualTo(5L * GROUPS);
        assertThat(summary.remainingOnlyOriginCount()).isZero();
        assertThat(summary.remainingOnlyDestinationCount()).isEqualTo(GROUPS);
        assertThat(summary.remainingDuplicateCount()).isEqualTo(2L * GROUPS);
        assertThat(summary.remainingDifferentCount()).isEqualTo(3L * GROUPS);
        assertThat(summary.hitRowCount()).isEqualTo(4L * GROUPS);
        assertThat(summary.excludedRowCount()).isEqualTo(3L * GROUPS);
        assertThat(summary.fieldCounts()).isEqualTo(Map.of("Amount", 2L * GROUPS, "memo", 2L * GROUPS));
        assertThat(summary.ruleHits()).extracting(FilterSummary.RuleHit::ruleId, FilterSummary.RuleHit::matchedRows)
            .containsExactlyInAnyOrder(tuple(rules.get(0), 2L * GROUPS), tuple(rules.get(1), 3L * GROUPS));
    }

    @ParameterizedTest @EnumSource(MetadataDbType.class)
    void multipleWorkersProduceTheSamePublishedVersionContentsAsOneWorker(MetadataDbType dialect) throws Exception {
        var rules = prepare(dialect);
        var serial = filters(dialect, 1).apply(fixture.runId, new SavedFilters.Apply(RuleApiTest.id(), rules));
        verifyTotals(serial, rules);
        var expected = artifacts(serial.filterId());
        assertThat(expected.details()).hasSize(GROUPS * ROWS.size());
        assertThat(expected.hits()).hasSize(5 * GROUPS);
        assertThat(expected.patterns()).hasSize(3);
        for (var pattern : expected.patterns())
            assertThat(((Number) pattern.get("DIFFERENT_COUNT")).longValue()).isEqualTo(GROUPS);
        for (int workers : List.of(2, 4)) {
            var parallel = filters(dialect, workers).apply(fixture.runId, new SavedFilters.Apply(RuleApiTest.id(), rules));
            assertThat(parallel.filterId()).isNotEqualTo(serial.filterId());
            assertThat(parallel).usingRecursiveComparison().ignoringFields("filterId").isEqualTo(serial);
            assertThat(artifacts(parallel.filterId())).isEqualTo(expected);
        }
    }

    @Test
    void failingSecondChunkInterruptsTheFirstChunkBeforeRollback() throws Exception {
        var dialect = MetadataDbType.GAUSSDB;
        var rules = prepare(dialect);
        String slowRow = "[\"2.01\",\"blocked\"]";
        String badRow = "invalid-second-chunk-json";
        // With two workers, DIFF_NO 2 and 130 start the first and second 64-row chunks.
        fixture.jdbc.update("UPDATE TSS_BCOMP_FD_1 SET ORIGIN_ROW_JSON=? WHERE RUN_ID=? AND DIFF_NO=2", slowRow, fixture.runId);
        fixture.jdbc.update("UPDATE TSS_BCOMP_FD_1 SET ORIGIN_ROW_JSON=? WHERE RUN_ID=? AND DIFF_NO=130", badRow, fixture.runId);
        var slowStarted = new CountDownLatch(1);
        var interrupted = new AtomicBoolean();
        var store = new FilterStore(fixture.jdbc.getDataSource(), MetadataSqlDialect.forType(dialect), CLOCK, 2, 1) {
            @Override List<String> strings(String data, boolean nullableItems, String code) {
                try {
                    if (slowRow.equals(data)) {
                        slowStarted.countDown();
                        new CountDownLatch(1).await(5, TimeUnit.SECONDS);
                    } else if (badRow.equals(data)) {
                        assertThat(slowStarted.await(5, TimeUnit.SECONDS)).isTrue();
                    }
                } catch (InterruptedException cancelled) {
                    if (slowRow.equals(data)) interrupted.set(true);
                    Thread.currentThread().interrupt();
                }
                return super.strings(data, nullableItems, code);
            }
        };
        stores.add(store);
        var service = new SavedFilters(store, new DifferenceRules(store));
        assertThatThrownBy(() -> service.apply(fixture.runId, new SavedFilters.Apply(RuleApiTest.id(), rules)))
            .isInstanceOfSatisfying(ApiException.class, error -> assertThat(error.code()).isEqualTo("ARCHIVE_ROW_INVALID"));
        assertThat(interrupted.get()).as("earlier worker cancelled while waiting").isTrue();
        for (String table : List.of("RUN", "DETAIL", "HIT", "PATTERN"))
            assertThat(fixture.count(table)).isZero();
    }

    @ParameterizedTest @EnumSource(MetadataDbType.class)
    void failureOnLastPageRollsBackEveryDerivedTableAndTheSameRequestCanBeRetried(MetadataDbType dialect) throws Exception {
        var rules = prepare(dialect);
        var service = filters(dialect, 4);
        var previous = service.apply(fixture.runId, new SavedFilters.Apply(RuleApiTest.id(), rules));
        var expected = artifacts(previous.filterId());
        long last = 2L * GROUPS * ROWS.size();
        assertThat(fixture.jdbc.update("UPDATE TSS_BCOMP_FD_1 SET FIELDS_JSON='bad' WHERE RUN_ID=? AND DIFF_NO=?", fixture.runId, last)).isOne();

        var request = new SavedFilters.Apply(RuleApiTest.id(), rules);
        assertThatThrownBy(() -> service.apply(fixture.runId, request))
            .isInstanceOfSatisfying(ApiException.class, error -> assertThat(error.code()).isEqualTo("ARCHIVE_ROW_INVALID"));
        assertThat(fixture.count("RUN")).isOne();
        assertThat(fixture.count("DETAIL")).isEqualTo(expected.details().size());
        assertThat(fixture.count("HIT")).isEqualTo(expected.hits().size());
        assertThat(fixture.count("PATTERN")).isEqualTo(expected.patterns().size());
        assertThat(service.latest(fixture.runId)).isEqualTo(previous);
        assertThat(artifacts(previous.filterId())).isEqualTo(expected);

        assertThat(fixture.jdbc.update("UPDATE TSS_BCOMP_FD_1 SET FIELDS_JSON=? WHERE RUN_ID=? AND DIFF_NO=?", AMOUNT, fixture.runId, last)).isOne();
        var recovered = service.apply(fixture.runId, request);
        assertThat(recovered.filterId()).isNotEqualTo(previous.filterId());
        verifyTotals(recovered, rules);
        assertThat(artifacts(recovered.filterId())).isEqualTo(expected);
        assertThat(service.latest(fixture.runId)).isEqualTo(recovered);
        assertThat(service.apply(fixture.runId, request)).isEqualTo(recovered);
        assertThat(fixture.count("RUN")).isEqualTo(2);
    }
}
