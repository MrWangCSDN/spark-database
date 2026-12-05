package cn.sunline.tss.tssveri.spark;

import org.apache.spark.HashPartitioner;
import org.apache.spark.api.java.JavaPairRDD;
import scala.Tuple2;

import java.io.Serializable;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;

/** Routes complete keys by their physical cardinality on both sides. */
final class CompleteKeyMatcher {
    private CompleteKeyMatcher() {}

    static JavaPairRDD<String, CountedRow> route(JavaPairRDD<String, CountedRow> origin,
            JavaPairRDD<String, CountedRow> destination, HashPartitioner partitioner) {
        var members = origin.union(destination).filter(pair -> !pair._2().multiset);
        int partitions = partitioner.numPartitions();
        // Only counts and occupied shard numbers are collected under a business key.
        var counts = members.mapToPair(pair -> {
            CountedRow row = pair._2();
            return new Tuple2<>(row.businessKey, new Census(row, shard(row, partitions)));
        }).reduceByKey(partitioner, Census::merge);

        var headers = counts.flatMapToPair(pair -> {
            var census = pair._2();
            SideCounts header = new SideCounts(census.origin, census.destination);
            return census.shards.stream().map(shard ->
                new Tuple2<>(new SortKey(pair._1(), shard, null), header)).iterator();
        });
        var rows = members.mapToPair(pair -> {
            CountedRow row = pair._2();
            return new Tuple2<>(new SortKey(row.businessKey, shard(row, partitions), row.values),
                new SideCounts(row.originSide ? row.count : 0, row.originSide ? 0 : row.count));
        });
        // Spark's external sort spills large shards. Each iterator holds one header and one member,
        // even when a single business key has millions of different row payloads.
        return headers.union(rows).repartitionAndSortWithinPartitions(partitioner, new SortOrder())
            .mapPartitionsToPair(AnnotatedMembers::new);
    }

    private static int shard(CountedRow row, int partitions) {
        return Math.floorMod(Arrays.hashCode(row.values), partitions);
    }

    private static final class Census implements Serializable {
        long origin, destination;
        final HashSet<Integer> shards = new HashSet<>();
        Census(CountedRow row, int shard) {
            if (row.originSide) origin = row.count;
            else destination = row.count;
            shards.add(shard);
        }
        Census merge(Census other) {
            origin = Math.addExact(origin, other.origin);
            destination = Math.addExact(destination, other.destination);
            shards.addAll(other.shards);
            return this;
        }
    }

    private static final class SideCounts implements Serializable {
        final long origin, destination;
        SideCounts(long origin, long destination) { this.origin = origin; this.destination = destination; }
    }

    private static final class SortKey implements Serializable {
        final String key;
        final int shard;
        final String[] values;
        SortKey(String key, int shard, String[] values) {
            this.key = key;
            this.shard = shard;
            this.values = values;
        }
        @Override public int hashCode() { return 31 * key.hashCode() + shard; }
    }

    private static final class SortOrder implements Comparator<SortKey>, Serializable {
        private static final Comparator<String> FIELD_ORDER = Comparator.nullsFirst(Comparator.naturalOrder());
        public int compare(SortKey a, SortKey b) {
            int key = a.key.compareTo(b.key);
            if (key != 0) return key;
            int shard = Integer.compare(a.shard, b.shard);
            if (shard != 0) return shard;
            if (a.values == b.values) return 0;
            if (a.values == null) return -1;
            if (b.values == null) return 1;
            return Arrays.compare(a.values, b.values, FIELD_ORDER);
        }
    }

    private static final class AnnotatedMembers implements Iterator<Tuple2<String, CountedRow>> {
        private final Iterator<Tuple2<SortKey, SideCounts>> rows;
        private SortKey headerKey;
        private SideCounts header;
        private long originNumber, destinationNumber;
        AnnotatedMembers(Iterator<Tuple2<SortKey, SideCounts>> rows) { this.rows = rows; }
        public boolean hasNext() { return rows.hasNext(); }
        public Tuple2<String, CountedRow> next() {
            var entry = rows.next();
            if (entry._1().values == null) {
                headerKey = entry._1();
                header = entry._2();
                originNumber = 0;
                destinationNumber = 0;
                entry = rows.next();
            }
            SortKey key = entry._1();
            if (headerKey == null || headerKey.shard != key.shard || !headerKey.key.equals(key.key))
                throw new IllegalStateException("完整核对键缺少分片行数");
            SideCounts member = entry._2();
            CountedRow row = new CountedRow(key.key, key.values, false);
            row.originSide = member.origin > 0;
            row.count = row.originSide ? member.origin : member.destination;
            String group = row.businessKey;
            if (header.origin > 1 || header.destination > 1) {
                row.duplicateOriginCount = header.origin;
                row.duplicateDestinationCount = header.destination;
                // Number distinct raw payloads in sorted order within each shard and side.
                // The bounded sample reservoir retains this short identity even for very wide rows.
                long number = row.originSide ? ++originNumber : ++destinationNumber;
                group = row.businessKey + '\0' + entry._1().shard + (row.originSide ? "O" : "D") + number;
            }
            return new Tuple2<>(group, row);
        }
    }
}
