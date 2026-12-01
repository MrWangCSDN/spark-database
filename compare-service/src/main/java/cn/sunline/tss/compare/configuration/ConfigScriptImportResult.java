package cn.sunline.tss.compare.configuration;

public record ConfigScriptImportResult(
    boolean saved,
    boolean cacheRefreshed,
    long configurationCount,
    long fieldCount,
    long tableSqlCount,
    String warning,
    ResultCleanupSummary cleanup,
    String storageWarning
) {
    public ConfigScriptImportResult(boolean saved,boolean cacheRefreshed,long configurationCount,long fieldCount,
                                  long tableSqlCount,String warning,ResultCleanupSummary cleanup) {
        this(saved,cacheRefreshed,configurationCount,fieldCount,tableSqlCount,warning,cleanup,null);
    }
}
