package cn.sunline.tss.compare.configuration;

public record ResultCleanupSummary(int retentionDays,String cutoff,long deletedResults,long deletedDetails,
                                   long deletedFieldPatterns,long deletedFieldCounts,long deletedLegacyDetails,
                                   long deletedFullArchives,long deletedFullRecords,String fullArchiveCutoff) {
    public ResultCleanupSummary(int retentionDays,String cutoff,long deletedResults,long deletedDetails,
                                long deletedFieldPatterns,long deletedFieldCounts,long deletedLegacyDetails,
                                long deletedFullArchives,long deletedFullRecords) {
        this(retentionDays,cutoff,deletedResults,deletedDetails,deletedFieldPatterns,deletedFieldCounts,
            deletedLegacyDetails,deletedFullArchives,deletedFullRecords,null);
    }
    public ResultCleanupSummary(int retentionDays,String cutoff,long deletedResults,long deletedDetails,
                                long deletedFieldPatterns,long deletedFieldCounts,long deletedLegacyDetails) {
        this(retentionDays,cutoff,deletedResults,deletedDetails,deletedFieldPatterns,deletedFieldCounts,deletedLegacyDetails,0,0);
    }
}
