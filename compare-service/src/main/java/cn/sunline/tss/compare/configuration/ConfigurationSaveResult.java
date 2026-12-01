package cn.sunline.tss.compare.configuration;

public record ConfigurationSaveResult(ConfigurationDetail configuration,boolean saved,
                                      boolean cacheRefreshed,String warning,String storageWarning) {
    public ConfigurationSaveResult(ConfigurationDetail configuration,boolean saved,boolean cacheRefreshed,String warning) {
        this(configuration,saved,cacheRefreshed,warning,null);
    }
}
