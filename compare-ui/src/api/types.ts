export interface PageResult<T> { items: T[]; page: number; size: number; total: number }
export interface TaskSummary {
  bcompIndex: number; configurationName: string; taskBusinessDate: string; verifyBusinessDate?: string | null;
  taskBatch: string; timeNode: string; createdAt: string; startedAt?: string | null; endedAt?: string | null;
  taskState: string | null; taskResult?: string | null; failureReason?: string | null; file1Count?: number | null;
  file2Count?: number | null; file1SuccessCount?: number | null; file2SuccessCount?: number | null;
  file1FailureCount?: number | null; file2FailureCount?: number | null; readMode?: string | null; resultDate?: string | null
}
export interface DifferenceSummary { businessKey: string; oldContent: string; newContent: string; lineResult: string; reason: string }
export interface DashboardSummary { serviceStatus: string; runningCount: number; todayCompletedCount: number; todayDifferenceCount: number; updatedAt: string; recentTasks: TaskSummary[] }
export interface BasicConfiguration { sourceTableName?: string | null; configurationName?: string | null; configurationScope?: string | null; bcompIndex: number; name: string; module: string; memo: string; range: string; timeNode: string; state: string; partitionNum: number | null; maxPartitionNum?: number | null; sampleLimit?: number | null; dateMode: string | null }
export type RecordQuerySide = 'origin' | 'destination'
export interface RecordQueryLookup { table: string; keys: Record<string, string> }
export type RecordQueryConfiguration = Partial<Record<RecordQuerySide, RecordQueryLookup>>
export interface TableSqlConfiguration {
  origDatabaseId: number; destDatabaseId: number; origSql: string; destSql: string;
  recordQuery?: RecordQueryConfiguration | null
}
export interface FieldRule { name: string; type: string; memo: string; oldIndex: number; newIndex: number; indexFlag: string; enumFlag: string; enumIndex: number | null; partitionFlag: string; ignoreValue: string | null; ignoreFlag: string }
export interface KeyOption { type: 'PRIMARY_KEY' | 'UNIQUE_INDEX'; name: string; columns: string[] }
export interface ConfigurationSqlAnalysis {
  sourceTable: string
  targetTable: string
  fields: FieldRule[]
  keyOptions: KeyOption[]
}
export interface ConfigurationDetail { basic: BasicConfiguration; tableSql: TableSqlConfiguration; fields: FieldRule[]; recordQueryInvalid?: boolean }
export interface ConfigurationSaveResult { configuration: ConfigurationDetail; saved: boolean; cacheRefreshed: boolean; warning?: string | null; storageWarning?: string | null }
export interface FullStorage { full: boolean; tableName: string | null; ready: boolean; message: string | null }
export interface ResultCleanupSummary { retentionDays: number; cutoff: string; fullArchiveCutoff?: string | null; deletedResults: number; deletedDetails: number; deletedFieldPatterns: number; deletedFieldCounts: number; deletedLegacyDetails: number; deletedFullArchives?: number; deletedFullRecords?: number }
export interface ConfigScriptImportResult { saved: boolean; cacheRefreshed: boolean; configurationCount: number; fieldCount: number; tableSqlCount: number; warning?: string | null; storageWarning?: string | null; cleanup?: ResultCleanupSummary }
export interface ConfigurationOptions { fieldMatchByName?: boolean; states: string[]; enums: Array<{ index: number; oldValue: string; newValue: string }>; ignoreValues: Array<{ id: number; value: string }> }
export interface DatabaseSummary { databaseId: number; databaseName: string | null; url: string; user: string; driver: string; encryption: string; passwordConfigured: boolean }
export interface DatabaseSaveRequest { databaseId: number; databaseName: string; url: string; user: string; driver: string; encryption: string; newPassword: string | null }
export interface DatabaseConnectionTestResult { success: boolean; databaseProduct: string; databaseVersion: string; elapsedMs: number }
export interface TssExportIssue {
  bcompIndex: number; bcompIndexText?: string; comparisonCode: string | null; sourceTableName: string | null; configurationName: string
  module: string | null; reviserName: string | null; reviserUsername: string | null; code: string; message: string
}
export interface ApiError {
  code: string; message: string; traceId: string; analysis?: ConfigurationSqlAnalysis
  total?: number; issues?: TssExportIssue[]
}

export type BatchScope = 'ALL' | 'SELECTED' | 'FAILED'
export type BatchTaskStatus = 'ALL' | 'WAITING' | 'RUNNING' | 'CONSISTENT' | 'DIFFERENCE' | 'FAILED' | 'CANCELLED' | 'OTHER'
export interface BatchRequest {
  scope: BatchScope; configurationIds?: number[]; excludedIds?: number[]; taskBusinessDate?: string;
  verifyBusinessDate?: string; timeNode?: string; sourceBatchId?: string; requestId?: string; previewFingerprint?: string;
  originDatabaseId?: number; destinationDatabaseId?: number; useConfigurationDatabases?: boolean
}
export interface BatchPreviewItem {
  bcompIndex: number; configurationName: string; module: string | null; timeNode: string | null;
  verifyBusinessDate: string | null; ready: boolean; issueCode: string | null; issueMessage: string | null;
  configurationChanged: boolean; configurationChangeUnknown?: boolean; databaseContext?: TaskDatabaseContext | null
}
export interface BatchPreview {
  fingerprint: string; taskBusinessDate: string; verifyBusinessDate: string | null; totalCount: number;
  readyCount: number; blockedCount: number; changedCount: number; items: BatchPreviewItem[];
  databaseContext: TaskDatabaseContext | null
}
export interface BatchSummary {
  batchId: string; taskBusinessDate: string; verifyBusinessDate: string | null; createdAt: string; sourceBatchId: string | null;
  totalCount: number; waitingCount: number; runningCount: number; consistentCount: number; differenceCount: number;
  failedCount: number; cancelledCount: number; otherCount: number; endedCount: number;
  databaseContext: TaskDatabaseContext | null
}
export interface BatchRuntime { tasksEnabled: boolean; concurrency: number; maxBatchSize: number }

export interface TaskDatabaseContext {
  originDatabaseId: number | null; originDatabaseName: string | null;
  destinationDatabaseId: number | null; destinationDatabaseName: string | null;
  contextSource?: 'TASK_SNAPSHOT' | 'CONFIGURATION_FALLBACK'
}

export interface DailyResult extends TaskDatabaseContext {
  sourceTableName?: string | null; configurationDisplayName?: string | null; configurationScope?: string | null;
  bcompIndex: number; resultDate: string; runId: string; taskBusiDate: string; taskBatch: string; timeNode: string;
  configurationName: string; configurationModule: string | null; reviserName: string | null; reviserUsername: string | null; originCount: number; destinationCount: number; matchedCount: number;
  onlyOriginCount: number; onlyDestinationCount: number; differentCount: number; detailLimit: number;
  duplicateOriginCount?: number; duplicateDestinationCount?: number; duplicateSamples?: number;
  originSamples: number; destinationSamples: number; differentSamples: number; publishedAt: string; detailsExpired: string
  current?: CurrentDifferenceView | null
}
export interface DailyResults {
  results: PageResult<DailyResult>;
  connections: Array<TaskDatabaseContext & { objectCount: number }>
}
export interface DailySamples {
  summary: DailyResult; items: DailySample[];
  page: number; size: number; total: number
}
export interface SampleKeyField { name: string; label?: string | null }
export interface SampleKey extends SampleKeyField {
  value: string | null; originRawValue: string | null; destinationRawValue: string | null
}
export interface DailySample {
  businessKey: string; sampleNo?: number | null;
  detail: {
    keys?: SampleKey[] | null; rawKeysAvailable?: boolean | null; truncated: boolean;
    fields: Array<{ name: string; label?: string | null; originValue: string | null; destinationValue: string | null }>
  }
}
export type SampleDifferenceType = '2' | '3' | '4'
export type DifferenceCategory = SampleDifferenceType | '5'
export interface SampleQueryContext {
  available: boolean; unavailableReason?: string | null; keys: SampleKeyField[];
  originSql?: string | null; destinationSql?: string | null
  decimalFields?: Record<RecordQuerySide, string[]>
}
export interface RecordQueryRequest {
  version: string; type: SampleDifferenceType; sampleNo: number; allFields: boolean; queryAllColumns?: boolean; filterId?: string
}
export interface RecordQueryParameter { type: string; value: string | null }
export interface RecordQueryColumn { name: string; type: string; different?: boolean }
export interface RecordQuerySideResult {
  side: RecordQuerySide; databaseId: number | null; databaseName: string | null;
  sql: string | null; parameters: RecordQueryParameter[]; columns: RecordQueryColumn[];
  rows: Array<Array<string | null>>; hasMore: boolean; truncated: boolean;
  errorCode?: string | null; errorMessage?: string | null
}
export interface RecordQueryResult {
  queriedAt: string; allFields: boolean; queryAllColumns?: boolean; sides: RecordQuerySideResult[]
}
export interface FieldPattern {
  patternId: string; fields: string[]; differentCount: number; sampleCount: number; collapsedPatternCount: number
}

export type DifferenceRuleAction = 'FIELD' | 'ROW'
export interface DifferenceRuleCommand {
  name: string
  conditionSql: string
  action: DifferenceRuleAction
  fields: string[]
  enabled: boolean
  configurationIds: number[]
}
export interface DifferenceRule extends DifferenceRuleCommand {
  ruleId: string
  version: number
  createdAt: string
  updatedAt: string
  latestIssues?: Array<{ configurationId: number; runId: string; publishedAt: string; reason: string }>
}
export type FrozenRule = DifferenceRule & { invalidReason?: string }
export interface FilterSummary {
  filterId: string
  archiveRunId: string
  state: 'COMPLETE'
  createdAt: string
  completedAt: string
  originalOnlyOriginCount: number
  originalOnlyDestinationCount: number
  originalDifferentCount: number
  remainingOnlyOriginCount: number
  remainingOnlyDestinationCount: number
  remainingDifferentCount: number
  originalDuplicateCount?: number
  remainingDuplicateCount?: number
  hitRowCount: number
  excludedRowCount: number
  fieldCounts: Record<string, number>
  rules: FrozenRule[]
  ruleHits: Array<{ ruleId: string; name: string; matchedRows: number }>
}
export interface CurrentDifferenceView {
  state: 'READY' | 'UNSUPPORTED' | 'FAILED' | 'DEFERRED'
  runId: string
  tableName?: string | null
  ignoreSqlAllowed: boolean
  message?: string | null
  errorCode?: string | null
  revision?: string | null
  summary?: FilterSummary | null
}
export interface FilterBatchResult {
  items: Array<{ runId: string; status: 'COMPLETE' | 'SKIPPED' | 'FAILED'; filterId?: string; errorCode?: string; message?: string }>
  completedCount: number
  skippedCount: number
  failedCount: number
}
