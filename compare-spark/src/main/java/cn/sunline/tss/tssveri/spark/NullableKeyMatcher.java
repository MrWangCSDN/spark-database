package cn.sunline.tss.tssveri.spark;

import org.apache.spark.HashPartitioner;
import org.apache.spark.api.java.JavaPairRDD;
import org.apache.spark.sql.Row;
import scala.Tuple2;

import java.io.Serializable;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;

/** Routes unique SQL NULL keys into field comparison after raw-identity reduction. */
final class NullableKeyMatcher {
    private NullableKeyMatcher() {}

    static JavaPairRDD<String, Tuple2<Iterable<CountedRow>, Iterable<CountedRow>>> groups(
            JavaPairRDD<String, CountedRow> origin, JavaPairRDD<String, CountedRow> destination, List<Row> fields) {
        int[] keyPositions = IntStream.range(0, fields.size())
            .filter(position -> "1".equals(fields.get(position).getAs("FIELD_INDEX_FLAG")))
            .toArray();
        var partitioner = new HashPartitioner(Math.max(origin.getNumPartitions(), destination.getNumPartitions()));
        var originCandidates = origin.filter(pair -> hasNullKey(pair._2(), keyPositions));
        var destinationCandidates = destination.filter(pair -> hasNullKey(pair._2(), keyPositions));

        // The canonical-key shuffle carries at most one raw identity per side when its count is one.
        var routes = countKeys(originCandidates, true).union(countKeys(destinationCandidates, false))
            .reduceByKey(partitioner, KeyOccurrences::merge)
            .filter(pair -> pair._2().originCount == 1 && pair._2().destinationCount == 1)
            .flatMapToPair(pair -> Arrays.asList(new Tuple2<>(pair._2().originIdentity, pair._1()),
                new Tuple2<>(pair._2().destinationIdentity, pair._1())).iterator())
            // Identical rows on both sides emit the same route. The raw identity includes the canonical key.
            .reduceByKey(partitioner, (canonicalKey, duplicate) -> canonicalKey);

        var complete = CompleteKeyMatcher.route(origin, destination, partitioner);
        var routedOrigin = routeRows(origin, originCandidates, routes, keyPositions, partitioner)
            .union(complete.filter(pair -> pair._2().originSide));
        var routedDestination = routeRows(destination, destinationCandidates, routes, keyPositions, partitioner)
            .union(complete.filter(pair -> !pair._2().originSide));
        return routedOrigin.cogroup(routedDestination, partitioner);
    }

    private static boolean hasNullKey(CountedRow row, int[] keyPositions) {
        if (!row.multiset) return false;
        for (int position : keyPositions) {
            if (row.values[position] == null) return true;
        }
        return false;
    }

    private static JavaPairRDD<String, KeyOccurrences> countKeys(JavaPairRDD<String, CountedRow> candidates,
                                                                  boolean origin) {
        return candidates.mapToPair(pair -> {
            CountedRow row = pair._2();
            int count = row.count == 1 ? 1 : 2;
            String identity = count == 1 ? pair._1() : null;
            KeyOccurrences occurrences = origin ? new KeyOccurrences(count, identity, 0, null)
                : new KeyOccurrences(0, null, count, identity);
            return new Tuple2<>(row.businessKey, occurrences);
        });
    }

    private static JavaPairRDD<String, CountedRow> routeRows(JavaPairRDD<String, CountedRow> rows,
                                                              JavaPairRDD<String, CountedRow> candidates,
                                                              JavaPairRDD<String, String> routes, int[] keyPositions,
                                                              HashPartitioner partitioner) {
        var bypass = rows.filter(pair -> pair._2().multiset && !hasNullKey(pair._2(), keyPositions)).partitionBy(partitioner);
        var joined = candidates.leftOuterJoin(routes, partitioner);
        var unpromoted = joined.filter(pair -> !pair._2()._2().isPresent()).mapValues(Tuple2::_1);
        var promoted = joined.filter(pair -> pair._2()._2().isPresent()).mapToPair(pair -> {
            CountedRow row = pair._2()._1();
            return new Tuple2<>(pair._2()._2().get(), new CountedRow(row.businessKey, row.values, false));
        }).partitionBy(partitioner);
        // Each branch has the same partitioner, so the union and final cogroup can preserve it.
        return bypass.union(unpromoted).union(promoted);
    }

    private static final class KeyOccurrences implements Serializable {
        private final int originCount;
        private final String originIdentity;
        private final int destinationCount;
        private final String destinationIdentity;

        private KeyOccurrences(int originCount, String originIdentity, int destinationCount, String destinationIdentity) {
            this.originCount = originCount;
            this.originIdentity = originIdentity;
            this.destinationCount = destinationCount;
            this.destinationIdentity = destinationIdentity;
        }

        private KeyOccurrences merge(KeyOccurrences other) {
            int originTotal = Math.min(2, originCount + other.originCount);
            int destinationTotal = Math.min(2, destinationCount + other.destinationCount);
            String uniqueOrigin = originTotal == 1 ? (originCount == 1 ? originIdentity : other.originIdentity) : null;
            String uniqueDestination = destinationTotal == 1
                ? (destinationCount == 1 ? destinationIdentity : other.destinationIdentity) : null;
            return new KeyOccurrences(originTotal, uniqueOrigin, destinationTotal, uniqueDestination);
        }
    }
}
