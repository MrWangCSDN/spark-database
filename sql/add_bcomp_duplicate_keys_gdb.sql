-- GDB / MySQL-compatible metadata schema. Run before updating the service and Spark.
-- One ALTER per table preserves the count invariant throughout the upgrade.
-- The two legacy CHECK constraints had server-assigned names.
SET @bd_has_check_catalog = (SELECT COUNT(*) FROM information_schema.TABLES
    WHERE LOWER(TABLE_SCHEMA)='information_schema' AND UPPER(TABLE_NAME)='CHECK_CONSTRAINTS');

SET @bd_old_checks = NULL;
SET @bd_inspect = IF(@bd_has_check_catalog > 0,
'SELECT GROUP_CONCAT(CONCAT(''DROP CHECK `'',REPLACE(t.CONSTRAINT_NAME,''`'',''``''),''`'') SEPARATOR '', '') INTO @bd_old_checks
 FROM information_schema.TABLE_CONSTRAINTS t JOIN information_schema.CHECK_CONSTRAINTS c
 ON c.CONSTRAINT_SCHEMA=t.CONSTRAINT_SCHEMA AND c.CONSTRAINT_NAME=t.CONSTRAINT_NAME
 WHERE t.CONSTRAINT_SCHEMA=DATABASE() AND UPPER(t.TABLE_NAME)=''TSS_BCOMP_RESULT_NEW'' AND t.CONSTRAINT_TYPE=''CHECK''
 AND REGEXP_REPLACE(LOWER(c.CHECK_CLAUSE),''[()`[:space:]]'','''') IN
 (''origin_count=matched_count+only_origin_count+different_count'',
 ''destination_count=matched_count+only_destination_count+different_count'')', 'SET @bd_old_checks = NULL');
PREPARE bd_scan_checks FROM @bd_inspect;
EXECUTE bd_scan_checks;
DEALLOCATE PREPARE bd_scan_checks;

SET @bd_alter = CONCAT('ALTER TABLE TSS_BCOMP_RESULT_NEW ', IFNULL(CONCAT(@bd_old_checks, ', '), ''),
    'ADD COLUMN DUPLICATE_ORIGIN_COUNT BIGINT NOT NULL DEFAULT 0, ',
    'ADD COLUMN DUPLICATE_DESTINATION_COUNT BIGINT NOT NULL DEFAULT 0, ',
    'ADD COLUMN DUPLICATE_SAMPLES BIGINT NOT NULL DEFAULT 0, ',
    'ADD CONSTRAINT ck_bcomp_res_dup_origin CHECK (ORIGIN_COUNT=MATCHED_COUNT+ONLY_ORIGIN_COUNT+DIFFERENT_COUNT+DUPLICATE_ORIGIN_COUNT), ',
    'ADD CONSTRAINT ck_bcomp_res_dup_dest CHECK (DESTINATION_COUNT=MATCHED_COUNT+ONLY_DESTINATION_COUNT+DIFFERENT_COUNT+DUPLICATE_DESTINATION_COUNT)');
PREPARE bd_alter_counts FROM @bd_alter;
EXECUTE bd_alter_counts;
DEALLOCATE PREPARE bd_alter_counts;

SET @bd_old_checks = NULL;
SET @bd_inspect = IF(@bd_has_check_catalog > 0,
'SELECT GROUP_CONCAT(CONCAT(''DROP CHECK `'',REPLACE(t.CONSTRAINT_NAME,''`'',''``''),''`'') SEPARATOR '', '') INTO @bd_old_checks
 FROM information_schema.TABLE_CONSTRAINTS t JOIN information_schema.CHECK_CONSTRAINTS c
 ON c.CONSTRAINT_SCHEMA=t.CONSTRAINT_SCHEMA AND c.CONSTRAINT_NAME=t.CONSTRAINT_NAME
 WHERE t.CONSTRAINT_SCHEMA=DATABASE() AND UPPER(t.TABLE_NAME)=''TSS_BCOMP_FULL_ARCHIVE_NEW'' AND t.CONSTRAINT_TYPE=''CHECK''
 AND REGEXP_REPLACE(LOWER(c.CHECK_CLAUSE),''[()`[:space:]]'','''') IN
 (''origin_count=matched_count+only_origin_count+different_count'',
 ''destination_count=matched_count+only_destination_count+different_count'')', 'SET @bd_old_checks = NULL');
PREPARE bd_scan_checks FROM @bd_inspect;
EXECUTE bd_scan_checks;
DEALLOCATE PREPARE bd_scan_checks;

SET @bd_alter = CONCAT('ALTER TABLE TSS_BCOMP_FULL_ARCHIVE_NEW ', IFNULL(CONCAT(@bd_old_checks, ', '), ''),
    'ADD COLUMN DUPLICATE_ORIGIN_COUNT BIGINT NOT NULL DEFAULT 0, ',
    'ADD COLUMN DUPLICATE_DESTINATION_COUNT BIGINT NOT NULL DEFAULT 0, ',
    'ADD COLUMN DUPLICATE_SAMPLES BIGINT NOT NULL DEFAULT 0, ',
    'ADD CONSTRAINT ck_bcomp_arc_dup_origin CHECK (ORIGIN_COUNT=MATCHED_COUNT+ONLY_ORIGIN_COUNT+DIFFERENT_COUNT+DUPLICATE_ORIGIN_COUNT), ',
    'ADD CONSTRAINT ck_bcomp_arc_dup_dest CHECK (DESTINATION_COUNT=MATCHED_COUNT+ONLY_DESTINATION_COUNT+DIFFERENT_COUNT+DUPLICATE_DESTINATION_COUNT)');
PREPARE bd_alter_counts FROM @bd_alter;
EXECUTE bd_alter_counts;
DEALLOCATE PREPARE bd_alter_counts;

ALTER TABLE TSS_BCOMP_FILTER_RUN_NEW
    ADD COLUMN ORIGINAL_DUPLICATE_COUNT BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN REMAINING_DUPLICATE_COUNT BIGINT NOT NULL DEFAULT 0;
