package cn.sunline.tss.compare.result;

import java.util.List;

public record DailyResultExportData(List<DatabaseSection> sections,List<Version> versions) {
    public record InvalidRule(String name,long version,String reason) {}
    public record Version(long configuration,String run,String mode,String revision,String filterId,
                          String tableName,String configurationName,List<InvalidRule> invalidRules) {
        public Version { invalidRules=List.copyOf(invalidRules); }
    }
    public DailyResultExportData(List<DatabaseSection> sections) {this(sections,List.of());}
    public DailyResultExportData { sections=List.copyOf(sections);versions=List.copyOf(versions); }

    public record DatabasePair(Long originDatabaseId,String originDatabaseName,
                               Long destinationDatabaseId,String destinationDatabaseName) {}

    public record DatabaseSection(DatabasePair pair,List<DomainRow> domainRows,List<TableRow> tableRows,List<FieldRow> fieldRows) {
        public DatabaseSection {
            domainRows=List.copyOf(domainRows);
            tableRows=List.copyOf(tableRows);
            fieldRows=List.copyOf(fieldRows);
        }
    }

    public record DomainRow(String domain,long originCount,long destinationCount,long onlyOriginCount,
                            long onlyDestinationCount,long differentCount,long duplicateOriginCount,long duplicateDestinationCount) {
        public DomainRow(String domain,long originCount,long destinationCount,long onlyOriginCount,long onlyDestinationCount,long differentCount) {
            this(domain,originCount,destinationCount,onlyOriginCount,onlyDestinationCount,differentCount,0,0);
        }
    }

    public record TableRow(long bcompIndex,String domain,String tableName,String reviser,long originCount,long destinationCount,
                           long onlyOriginCount,long onlyDestinationCount,long differentCount,String sourceTableName,String configurationName,String configurationScope,
                           long duplicateOriginCount,long duplicateDestinationCount) {
        public TableRow(long bcompIndex,String domain,String tableName,String reviser,long originCount,long destinationCount,long onlyOriginCount,long onlyDestinationCount,long differentCount,
                        String sourceTableName,String configurationName,String configurationScope) {
            this(bcompIndex,domain,tableName,reviser,originCount,destinationCount,onlyOriginCount,onlyDestinationCount,differentCount,sourceTableName,configurationName,configurationScope,0,0);
        }
        public TableRow(long bcompIndex,String domain,String tableName,String reviser,long originCount,long destinationCount,long onlyOriginCount,long onlyDestinationCount,long differentCount) {
            this(bcompIndex,domain,tableName,reviser,originCount,destinationCount,onlyOriginCount,onlyDestinationCount,differentCount,null,null,null);
        }
    }

    public record FieldRow(long bcompIndex,String domain,String tableName,String reviser,String fieldName,long differentCount,String sourceTableName,String configurationName,String configurationScope) {
        public FieldRow(long bcompIndex,String domain,String tableName,String reviser,String fieldName,long differentCount) {
            this(bcompIndex,domain,tableName,reviser,fieldName,differentCount,null,null,null);
        }
    }
}
