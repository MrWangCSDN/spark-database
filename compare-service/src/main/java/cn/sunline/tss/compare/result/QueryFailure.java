package cn.sunline.tss.compare.result;

/** Only messages authored here and at the query boundary are returned to the caller. */
final class QueryFailure extends Exception {
    private final String code;

    QueryFailure(String code,String message) {
        super(message);
        this.code=code;
    }

    String code() { return code; }

    static QueryFailure mappingRequired() {
        return new QueryFailure("LOOKUP_MAPPING_REQUIRED","无法确定业务键对应的物理主表列，请配置物理表回查映射");
    }

    static QueryFailure unsupportedKeyType() {
        return new QueryFailure("KEY_TYPE_UNSUPPORTED","此侧业务键类型或原始值无法无损绑定");
    }

    static QueryFailure timeout() {
        return new QueryFailure("QUERY_TIMEOUT","此侧数据库查询已超时");
    }
}
