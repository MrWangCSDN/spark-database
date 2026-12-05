package cn.sunline.tss.tssveri.spark;

import org.apache.spark.HashPartitioner;
import org.apache.spark.SparkConf;
import org.apache.spark.api.java.JavaSparkContext;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.RowFactory;
import org.apache.spark.sql.catalyst.expressions.GenericRowWithSchema;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.StructType;
import org.apache.spark.storage.StorageLevel;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import scala.Tuple2;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NullableKeyMatchingTest {
    private static final StructType FIELD_SCHEMA = new StructType()
        .add("FIELD_NAME", DataTypes.StringType).add("FIELD_MEMO", DataTypes.StringType)
        .add("FIELD_TYPE", DataTypes.StringType).add("FIELD_OLD_INDEX", DataTypes.IntegerType)
        .add("FIELD_NEW_INDEX", DataTypes.IntegerType).add("FIELD_INDEX_FLAG", DataTypes.StringType)
        .add("FIELD_IGNORE_FLAG", DataTypes.StringType).add("FIELD_IGNORE_VALUE", DataTypes.StringType)
        .add("FIELD_ENUM_INDEX", DataTypes.IntegerType);

    private static final List<Row> COMPOSITE_FIELDS = List.of(
        field("tenant", "1", 1, 1, true, false, null, null),
        field("id", "1", 2, 2, true, false, null, null),
        field("amount", "2", 3, 3, false, false, null, null),
        field("note", "1", 4, 4, false, false, null, null));

    private static JavaSparkContext spark;

    @BeforeAll static void startSpark() {
        spark = new JavaSparkContext(new SparkConf().setAppName("nullable-key-matching").setMaster("local[2]")
            .set("spark.serializer", "org.apache.spark.serializer.KryoSerializer")
            .set("spark.ui.enabled", "false").set("spark.driver.host", "127.0.0.1")
            .set("spark.driver.bindAddress", "127.0.0.1"));
    }

    @AfterAll static void stopSpark() {
        if (spark != null) spark.close();
    }

    @Test void reportsAFieldDifferenceForUniqueRowsWithTheSameNullKey() {
        var fields = List.of(
            field("amount", "2", 2, 1, false, false, null, null),
            field("id", "1", 3, 3, true, false, null, null),
            field("tenant", "1", 1, 2, true, false, null, null));
        var result = compare(fields, List.of(RowFactory.create(" A ", "100", null)),
            List.of(RowFactory.create("101", "A", null)));

        assertEquals(Map.of("amount", 1L), result.fieldCounts());
        assertTotals(result, 0, 0, 0, 1);
        var sample = result.samples("4").get(0);
        assertEquals("[null,\"A\"]", sample.key);
        assertEquals(List.of("amount"), sample.queryFields);
        assertEquals("100", sample.fields.get(0).originValue);
        assertEquals("101", sample.fields.get(0).destinationValue);
        assertNull(sample.keys.get(0).originRawValue);
        assertNull(sample.keys.get(0).destinationRawValue);
        assertEquals(" A ", sample.keys.get(1).originRawValue);
        assertEquals("A", sample.keys.get(1).destinationRawValue);
    }

    @Test void appliesConfiguredFieldRulesToUniqueNullableRows() {
        var fields = List.of(
            field("id", "1", 1, 1, true, false, null, null),
            field("amount", "2", 2, 2, false, false, null, null),
            field("text", "1", 3, 3, false, false, null, null),
            field("date", "4", 4, 4, false, false, null, null),
            field("status", "3", 5, 5, false, false, null, 10),
            field("ignored_field", "1", 6, 6, false, true, null, null),
            field("ignored_value", "1", 7, 7, false, false, "20", null));
        var origin = List.of(RowFactory.create(null, "1.00", " value ", "2026/12/03", "old", "first", " ignore "));
        var destination = List.of(RowFactory.create(null, "1", "value", "20261203", "new", "second", "changed"));
        var ignored = new HashMap<Integer, Set<String>>();
        ignored.put(20, new HashSet<>(Set.of("ignore")));

        assertTotals(compare(fields, origin, destination, ignored, enumRules()), 1, 0, 0, 0);
    }

    @Test void skipsAnEnumFieldWhenBothRawValuesAreNull() {
        var fields = List.of(field("id", "1", 1, 1, true, false, null, null),
            field("status", "3", 2, 2, false, false, null, 10));
        var rows = List.of(RowFactory.create("ordinary", null));

        var result = assertDoesNotThrow(() -> compare(fields, rows, rows, Map.of(), enumRules()));
        assertTotals(result, 1, 0, 0, 0);
    }

    @Test void comparesUniqueAllNullKeys() {
        assertTotals(compare(COMPOSITE_FIELDS, List.of(RowFactory.create(null, null, "1.00", "same")),
            List.of(RowFactory.create(null, null, "1", "same"))), 1, 0, 0, 0);
    }

    @Test void distinguishesNullKeyPositionsAndDifferentKeyValues() {
        var origin = List.of(RowFactory.create(null, "A", "1", "same"),
            RowFactory.create("literal", null, "1", "same"), RowFactory.create("empty", null, "1", "same"),
            RowFactory.create("non-null", null, "1", "same"));
        var destination = List.of(RowFactory.create("A", null, "1", "same"),
            RowFactory.create("literal", "NULL", "1", "same"), RowFactory.create("empty", "", "1", "same"),
            RowFactory.create("non-null", "value", "1", "same"));

        assertTotals(compare(COMPOSITE_FIELDS, origin, destination), 0, 4, 4, 0);
    }

    @Test void retainsRawMatchingForEmptyAndWhitespaceKeysWithANullNonKeyField() {
        var origin = List.of(RowFactory.create("empty", "", "1.00", null),
            RowFactory.create("whitespace", " ", "1", null));
        var destination = List.of(RowFactory.create("empty", "", "1", null),
            RowFactory.create("whitespace", "  ", "1", null));

        assertTotals(compare(COMPOSITE_FIELDS, origin, destination), 0, 2, 2, 0);
    }

    @Test void preservesPhysicalMultiplicityOfIdenticalRawRows() {
        var repeated = RowFactory.create("five-three", null, "1", "same");
        var origin = List.of(repeated, repeated, repeated, repeated, repeated,
            RowFactory.create("two-one", null, "1.00", "same"), RowFactory.create("two-one", null, "1.00", "same"),
            RowFactory.create("one-two", null, "1.00", "same"));
        var destination = List.of(repeated, repeated, repeated, RowFactory.create("two-one", null, "1", "same"),
            RowFactory.create("one-two", null, "1", "same"), RowFactory.create("one-two", null, "1", "same"));

        assertTotals(compare(COMPOSITE_FIELDS, origin, destination), 3, 5, 3, 0);
    }

    @Test void preservesRawContentMatchingWhenNullableDuplicatesHaveDistinctValues() {
        var shared = RowFactory.create("A", null, "2", "same");
        var origin = List.of(shared, RowFactory.create("A", null, "1.00", "same"));
        var destination = List.of(shared, RowFactory.create("A", null, "1", "same"));

        assertTotals(compare(COMPOSITE_FIELDS, origin, destination), 1, 1, 1, 0);
    }

    @Test void identicalRawIdentitiesProduceOnePairAndLeaveCachedInputsUnchanged() {
        var rows = List.of(RowFactory.create("A", null, "1", "same"));
        var fields = SparkHandlerTable.broadcastFields(spark, COMPOSITE_FIELDS);
        var origin = SparkHandlerTable.RddToPair(SparkHandlerTable.FIELD_OLD_INDEX, spark.parallelize(rows, 3), fields)
            .persist(StorageLevel.MEMORY_ONLY());
        var destination = SparkHandlerTable.RddToPair(SparkHandlerTable.FIELD_NEW_INDEX, spark.parallelize(rows, 3), fields)
            .persist(StorageLevel.MEMORY_ONLY());
        try {
            String rawIdentity = origin.first()._1();
            assertEquals(rawIdentity, destination.first()._1());
            var compared = NullableKeyMatcher.groups(origin, destination, COMPOSITE_FIELDS).collect();
            assertEquals(1, compared.size());
            var group = compared.get(0);
            assertEquals("[\"A\",null]", group._1());
            assertPromotedOnce(group._2()._1());
            assertPromotedOnce(group._2()._2());
            assertOriginal(rawIdentity, origin.first());
            assertOriginal(rawIdentity, destination.first());
        } finally {
            origin.unpersist(false);
            destination.unpersist(false);
            fields.destroy();
        }
    }

    @Test void keepsBothSidesOfAmbiguousCompleteKeysAsPhysicalRows() throws Exception {
        var repeated = RowFactory.create("A", "1", "1", "same");
        var other = RowFactory.create("A", "1", "2", "other");
        var result = compare(COMPOSITE_FIELDS, List.of(repeated, repeated), List.of(repeated, other, other));

        assertTotals(result, 0, 0, 0, 0);
        assertEquals(2, result.originCount());
        assertEquals(3, result.destinationCount());
        var samples = result.samples("5");
        assertEquals(2, samples.size());
        var sides = new HashSet<String>();
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        for (var sample : samples) {
            var detail = json.readTree(sample.json());
            sides.add(detail.path("duplicateSide").asText());
            assertEquals(2, detail.path("duplicateOriginCount").asLong());
            assertEquals(3, detail.path("duplicateDestinationCount").asLong());
            assertEquals("[\"A\",\"1\"]", sample.key);
        }
        assertEquals(Set.of("origin", "destination"), sides);
        assertTrue(result.fieldCounts().isEmpty());
    }

    @Test void preservesRawMatchingAcrossTenThousandDistinctRowsWithOneNullableKey() {
        var origin = IntStream.range(0, 10000).mapToObj(i -> RowFactory.create("skewed", null, "1", "old-" + i)).toList();
        var destination = List.of(RowFactory.create("skewed", null, "1", "old-0"),
            RowFactory.create("skewed", null, "1", "new"));

        assertTotals(compare(COMPOSITE_FIELDS, origin, destination), 1, 9999, 1, 0);
    }

    @Test void aOneSidedKeyCannotCrowdBothSidesOfAnotherKeyOutOfTheSample() {
        var leftOnly = RowFactory.create("A", "1", "1", "left");
        var inBoth = RowFactory.create("B", "2", "2", "both");
        var result = compare(COMPOSITE_FIELDS, List.of(leftOnly, leftOnly, inBoth), List.of(inBoth, inBoth));
        var selected = result.samples("5");
        assertEquals(2, selected.size());
        assertEquals(Set.of("origin", "destination"), selected.stream().map(row -> row.duplicateSide).collect(java.util.stream.Collectors.toSet()));
        assertTrue(selected.stream().allMatch(row -> "[\"B\",\"2\"]".equals(row.key)));
    }

    @Test void countsTheOriginSingletonWhenOnlyTheDestinationHasDuplicates() {
        var inBoth = RowFactory.create("A", "1", "1", "both");
        var destinationOnly = RowFactory.create("B", "2", "2", "destination");
        var result = compare(COMPOSITE_FIELDS, List.of(inBoth), List.of(inBoth, inBoth, destinationOnly, destinationOnly));
        assertTotals(result, 0, 0, 0, 0);
        assertEquals(1, result.duplicateOrigin);
        assertEquals(4, result.duplicateDestination);
        assertEquals(1, result.originCount());
        assertEquals(4, result.destinationCount());
    }

    @Test void preservesTenThousandDistinctMembersWithOneCompleteKey() {
        var origin = IntStream.range(0, 10000)
            .mapToObj(i -> RowFactory.create("skewed", "A", "1", "old-" + i)).toList();
        var result = compare(COMPOSITE_FIELDS, origin, List.of(RowFactory.create("skewed", "A", "1", "old-0")));
        assertTotals(result, 0, 0, 0, 0);
        assertEquals(10000, result.duplicateOrigin);
        assertEquals(1, result.duplicateDestination);
        assertEquals(2, result.samples("5").size());
    }

    @Test void comparesOrdinaryRowsUsingTheLargerInputPartitionCount() {
        var origin = List.of(RowFactory.create("ordinary", "1", "10", "same"));
        var destination = List.of(RowFactory.create("ordinary", "1", "11", "same"));

        var result = compare(COMPOSITE_FIELDS, origin, destination);
        assertTotals(result, 0, 0, 0, 1);
        assertEquals(Map.of("amount", 1L), result.fieldCounts());
    }

    private static Row field(String name, String type, int oldIndex, int newIndex, boolean key,
                             boolean ignoreField, String ignoreValue, Integer enumIndex) {
        return new GenericRowWithSchema(new Object[]{name, name, type, oldIndex, newIndex, key ? "1" : "0",
            ignoreField ? "1" : "0", ignoreValue, enumIndex}, FIELD_SCHEMA);
    }

    private static HashMap<Integer, HashMap<String, String>> enumRules() {
        var rules = new HashMap<Integer, HashMap<String, String>>();
        rules.put(10, new HashMap<>(Map.of("old", "new")));
        return rules;
    }

    private static ResultAggregate compare(List<Row> fields, List<Row> origin, List<Row> destination) {
        return compare(fields, origin, destination, Map.of(), new HashMap<>());
    }

    private static ResultAggregate compare(List<Row> fields, List<Row> origin, List<Row> destination,
                                           Map<Integer, Set<String>> ignored, HashMap<Integer, HashMap<String, String>> enums) {
        var broadcast = SparkHandlerTable.broadcastFields(spark, fields);
        try {
            var oldPairs = SparkHandlerTable.RddToPair(SparkHandlerTable.FIELD_OLD_INDEX, spark.parallelize(origin, 4), broadcast);
            var newPairs = SparkHandlerTable.RddToPair(SparkHandlerTable.FIELD_NEW_INDEX, spark.parallelize(destination, 3), broadcast);
            var grouped = NullableKeyMatcher.groups(oldPairs, newPairs, fields);
            assertEquals(new HashPartitioner(4), grouped.partitioner().get());
            return SparkHandlerTable.runTwoPass(grouped, 2,
                rows -> SparkHandlerTable.countPatternsPartition(rows, broadcast.value(), ignored, enums),
                (rows, selection) -> SparkHandlerTable.comparePartition(rows, broadcast.value(), ignored, enums,
                    2, selection.retainedIds(), selection.patternSampleLimit()));
        } finally {
            broadcast.destroy();
        }
    }

    private static void assertTotals(ResultAggregate result, long matched, long onlyOrigin, long onlyDestination, long different) {
        assertEquals(matched, result.matched, "matched");
        assertEquals(onlyOrigin, result.onlyOrigin, "origin only");
        assertEquals(onlyDestination, result.onlyDestination, "destination only");
        assertEquals(different, result.different, "field difference");
    }

    private static void assertPromotedOnce(Iterable<CountedRow> rows) {
        var iterator = rows.iterator();
        assertTrue(iterator.hasNext());
        var promoted = iterator.next();
        assertFalse(promoted.multiset);
        assertEquals(1, promoted.count);
        assertFalse(iterator.hasNext());
    }

    private static void assertOriginal(String rawIdentity, Tuple2<String, CountedRow> row) {
        assertEquals(rawIdentity, row._1());
        assertEquals("[\"A\",null]", row._2().businessKey);
        assertArrayEquals(new String[]{"A", null, "1", "same"}, row._2().values);
        assertTrue(row._2().multiset);
        assertEquals(1, row._2().count);
    }
}
