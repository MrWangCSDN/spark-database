# NULL-safe unique-key matching implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans. Complete the two tasks below with runtime RED/GREEN and independent review.

**Goal:** Match two unique rows with corresponding SQL NULL key fields through the normal field rules, preserving actual duplicate multiplicities.

**Architecture:** Preserve raw-identity reduction. Reduce bounded per-canonical-key physical counts (0/1/2+) plus at most one raw identity per side. Only (1,1) emits deduplicated raw-identity-to-canonical routes; left-join each already reduced raw identity to reroute a fresh non-multiset CountedRow. Final cogroup and all existing publication consumers stay unchanged.

**Tech Stack:** Java17, Spark3.4.0/3.5.3, Scala2.12, Kryo, H2/JUnit5.

**Spec:** /Users/wangshanhe/.codex/worktrees/bd-import-retention-20261126/obsidian/01 Engineering/bd/库表比对拆分-系统设计.md (2026-12-03 section), matching 数据模型/API接口 pages.

## Global constraints

- Preserve NULL positions in canonical JSON, raw key snapshots, 21 arguments, APIs, DDL and UI.
- SQL NULL keys only: empty/whitespace-only keys without SQL NULL keep existing behavior. NULL is not a wildcard or literal string.
- Actual multiplicity includes CountedRow.count; no distinct-row-only uniqueness decision.
- Preserve ordinary duplicate-key errors; actual nullable duplicates keep raw content/count matching.
- No Driver key collect/broadcast and no canonical-key cogroup of all payloads; bounded metadata only.
- No mutable reuse of cached CountedRow; no record or immutable Java collection introduced across Kryo boundaries.
- Both raw values NULL skips field comparison before enum lookup; otherwise retain existing comparison semantics.
- Keep source work in the existing linked codex branch. Canonical design lives only in the isolated Obsidian vault.

## Review focus

1. Identical raw rows on both sides emit duplicate routes: deduplicate before joining or counts double.
2. One distinct raw row with count2 is duplicate, not unique.
3. Different NULL positions, NULL/nonNULL, empty and literalNULL must not cross-match.
4. A huge nullable canonical group must aggregate bounded metadata, never a payload list/Map.
5. Persisted source rows and read-back raw keys must remain unchanged after promotion.

## Task 1 — bounded matching and normal NULL comparison

**Files:** new compare-spark/src/main/java/cn/sunline/tss/tssveri/spark/NullableKeyMatcher.java; modify SparkHandlerTable.java; new NullableKeyMatchingTest.java.

**Interface:** NullableKeyMatcher.groups(JavaPairRDD<String,CountedRow> origin, JavaPairRDD<String,CountedRow> destination, List<Row> fields) returns JavaPairRDD<String,Tuple2<Iterable<CountedRow>,Iterable<CountedRow>>>. Derive logical key positions from FIELD_INDEX_FLAG in the configured values order. SparkRun replaces its one raw cogroup call. compareRows skips both rawNULL fields.

- [x] Write and run runtime RED showing same nullable key/100 vs101 currently produces two singles instead of fieldDifferent1. Include enum bothNULL failing without skip.
- [x] Implement bounded count state (0/1/2+, raw identities only for count1), route dedup, HashPartitioner(max side partitions), candidate-only raw-key leftOuterJoin, fresh CountedRow on promotion. Preserve bypass/unpromoted partitioners with filter/mapValues; partitionBy only promoted rows (and any necessary preexisting side partition alignment), partitioner-aware union all three branches before final cogroup.
- [x] Test true value difference; numeric1.00/1; trim/date/enum/ignore field+value; bothNULL enum; identical rows; NULL positions/nonNULL/empty/literal; allNULL; duplicates5/3 and2/1; distinct raw duplicates; normal duplicates error; cached input unchanged; 10000-row skewed nullable group.
- [x] Run focused tests on JDK17, Spark3.4 and report RED/GREEN. Core implementer hands Maven back for integration/full suite; no concurrent Maven.
- [x] Independent review for spec coverage and bounded shuffle/key behavior.

## Task 2 — real JDBC publication and delivery

**Files:** new compare-spark/src/test/java/cn/sunline/tss/tssveri/spark/NullableKeyPublicationTest.java; README.md and docs/migration/intranet-build.md; canonical design evidence.

**Interface:** Uses unchanged SparkHandlerTable.main and real H2 metadata/business tables, ordinary DTL/field counts and per-config full FD tables.

- [x] Before Task1 production change, write/run RED for sampleLimit0/2/-1. Use fake composite nullable unique indexes and raw SQL projection values.
- [ ] Fixture expected source10/destination8, matched5, originOnly4, destinationOnly2, fieldDifferent1 (amount only), with semantic equal uniqueNULL rows, true changes, mismatch keys and duplicate5/3.
- [x] After core implementation run GREEN: ordinary limits respected, full saves4+2+1 rows; rawNULL keys preserved and all count identities hold.
- [x] Run full Spark3.4 verify and Spark3.5 verification; no repeated frontend/backend suites for unchanged code.
- [ ] Update operator docs and canonical evidence: replace actual Spark JAR and rerun to regenerate results; no SQL migration.
- [ ] Review whole change, commit/push authorized main, package Spark3.4 update and source ZIP with current prebuilt UI; verify contents/CRC/SHA/source commit. Never use parent clean, which would delete existing root target deliverables.

## Preflight rulings

User confirmed (2026-12-03): two corresponding NULL key fields equal; unique pair normal field comparison; actual duplicate content/count fallback retained. Core choice is a distributed raw-identity route join instead of canonical payload join or sorted hot-key stream: the former keeps every payload join key bounded and avoids concentrating a giant NULL group. Empty-only key behavior is outside requested NULL change. Driver collection and arbitrary duplicate pairing are prohibited.
