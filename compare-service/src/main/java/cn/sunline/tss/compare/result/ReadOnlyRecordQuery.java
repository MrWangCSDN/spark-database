package cn.sunline.tss.compare.result;

import cn.sunline.tss.compare.Database;
import cn.sunline.tss.compare.result.DailyResultRepository.QueryTarget;
import cn.sunline.tss.compare.result.RecordQueryResponse.Column;
import cn.sunline.tss.compare.result.RecordQueryResponse.Parameter;
import cn.sunline.tss.compare.result.RecordQueryResponse.Side;
import cn.sunline.tss.compare.result.RecordQuerySql.Names;

import com.fasterxml.jackson.core.io.JsonStringEncoder;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Driver;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static cn.sunline.tss.compare.result.BoundedQueryTransport.*;

@Component
final class ReadOnlyRecordQuery {
    static final int QUERY_SECONDS = 10;
    private static final String ROW_ALIAS = "rq_row";
    private static final List<Column> NO_COLUMNS = List.of();
    private static final List<List<String>> NO_ROWS = List.of();

    enum FieldScope { SUMMARY, QUERY, PHYSICAL }

    enum Family {
        POSTGRES, MYSQL, ORACLE, H2;

        String rowLimit(int rows) {
            return this==POSTGRES || this==MYSQL?" LIMIT "+rows:" FETCH FIRST "+rows+" ROWS ONLY";
        }

        static Family forProduct(String product) throws QueryFailure {
            String name = product.toLowerCase(Locale.ROOT);
            if (name.contains("postgres") || name.contains("gauss")) return POSTGRES;
            if (name.contains("oracle")) return ORACLE;
            if (name.contains("mysql") || name.contains("gbase") || name.contains("gdb") || name.contains("mariadb")
                || name.contains("oceanbase")) return MYSQL;
            if (name.equals("h2")) return H2;
            throw readOnlyUnavailable();
        }
    }

    /** Separates cancelling a JDBC call from the HTTP request thread. */
    static final class RunningQuery {
        private final long deadline;
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final AtomicReference<Statement> statement = new AtomicReference<>();
        private final AtomicReference<Connection> connection = new AtomicReference<>();
        private volatile String sql = "";
        private volatile List<Parameter> parameters = List.of();

        RunningQuery(long deadline) { this.deadline = deadline; }

        void check() throws QueryFailure {
            if (cancelled.get() || System.nanoTime()-deadline>=0 || Thread.currentThread().isInterrupted())
                throw QueryFailure.timeout();
        }

        boolean markCancelled() { return cancelled.compareAndSet(false,true); }

        void cancelJdbc() {
            var current = statement.get();
            var open = connection.get();
            try {
                if (current!=null) current.cancel();
            } catch (SQLException | RuntimeException ignored) {
                // Closing the connection below is the fallback for drivers without cancellation.
            } finally {
                if (open!=null) {
                    try { open.close(); }
                    catch (SQLException | RuntimeException ignored) { /* worker also owns the connection */ }
                }
            }
        }

        boolean timedOut() { return cancelled.get() || System.nanoTime()-deadline>=0; }

        Side failed(QueryTarget target,QueryFailure failure) {
            return new Side(target.side(),target.databaseId(),target.databaseName(),sql,parameters,NO_COLUMNS,NO_ROWS,
                false,false,failure.code(),failure.getMessage());
        }
    }

    Side run(QueryTarget target,RecordQuerySnapshot snapshot,RecordQuerySnapshot.Sample sample,
             String type,FieldScope scope,RunningQuery running) {
        try {
            running.check();
            return query(target,snapshot,sample,type,scope,running);
        } catch (QueryFailure failure) {
            return running.failed(target,failure);
        } catch (SQLTimeoutException failure) {
            return running.failed(target,QueryFailure.timeout());
        } catch (SQLException failure) {
            String state=failure.getSQLState();
            if (running.timedOut() || "57014".equals(state) || "HYT00".equals(state) || failure.getErrorCode()==1013
                || failure.getErrorCode()==3024)
                return running.failed(target,QueryFailure.timeout());
            if (scope==FieldScope.QUERY && ("42703".equals(state) || "42S22".equals(state)
                || "42122".equals(state) || failure.getErrorCode()==904))
                return running.failed(target,new QueryFailure("QUERY_SQL_UNSUPPORTED",
                    "核对 SQL 找不到本次核对保存的字段，请检查字段名与别名是否已变更"));
            return running.failed(target,queryFailed());
        } catch (Exception failure) {
            return running.failed(target,running.timedOut()?QueryFailure.timeout():queryFailed());
        }
    }

    private Side query(QueryTarget target,RecordQuerySnapshot snapshot,RecordQuerySnapshot.Sample sample,
                       String type,FieldScope scope,RunningQuery running) throws Exception {
        boolean origin = target.origin();
        var source = origin?snapshot.origin():snapshot.destination();
        var root = RecordQuerySql.validate(source);
        boolean physical=scope==FieldScope.PHYSICAL;
        var projection=physical?List.<String>of():projection(snapshot,source,origin,sample,type,scope);
        var differences = "4".equals(type) && sample.queryFields()!=null
            ? snapshot.fields().stream().filter(field -> sample.queryFields().contains(field.name())).toList()
            : List.<RecordQuerySnapshot.Field>of();
        var values = new ArrayList<RecordQueryKey>();
        for (var key : sample.keys()) {
            values.add(RecordQueryKey.from(source.column(key.field(),origin), origin?key.originRawValue():key.destinationRawValue()));
        }
        running.check();
        try (var connection = open(target.database())) {
            running.connection.set(connection);
            try {
                running.check();
                var metadata = connection.getMetaData();
                var family = Family.forProduct(metadata.getDatabaseProductName());
                startReadOnly(connection,metadata,family,running);
                String quote=metadata.getIdentifierQuoteString();
                if (!"\"".equals(quote) && !"`".equals(quote)) throw readOnlyUnavailable();
                var names=physical?identifierNames(connection,metadata,family,running):null;
                var lookup=physical?RecordQuerySql.lookup(root,source,origin,snapshot.keys(),differences,names):null;
                Set<String> highlights=physical?lookup.differentColumns():differences.stream()
                    .map(field -> source.column(field,origin).label()).collect(Collectors.toSet());
                var sql=buildQuery(metadata,names,quote,source,origin,projection,lookup,sample,values);
                var parameters=values.stream().filter(value -> value.raw()!=null).map(RecordQueryKey::parameter).toList();
                if (responseBytes(target,sql,parameters)>MAX_SIDE_BYTES)
                    throw new QueryFailure("QUERY_SQL_UNSUPPORTED","回查SQL或参数超过大小上限");
                var transport=describe(connection,running,values,family,quote,sql);
                if (responseBytes(target,transport.sql(),parameters)>MAX_SIDE_BYTES)
                    throw new QueryFailure("QUERY_SQL_UNSUPPORTED","回查SQL或参数超过大小上限");
                running.sql=transport.sql();
                running.parameters=parameters;
                running.check();
                try (var prepared=connection.prepareStatement(transport.sql())) {
                    running.statement.set(prepared);
                    try {
                        configure(prepared,values,transport.fetchedRows());
                        running.check();
                        try (var rows=prepared.executeQuery()) {
                            return collect(target,running,rows,transport,highlights,physical && family==Family.MYSQL);
                        }
                    } finally {
                        running.statement.set(null);
                    }
                }
            } finally {
                try {
                    if (!connection.getAutoCommit()) connection.rollback();
                } finally {
                    running.connection.set(null);
                }
            }
        }
    }

    private static BoundedQueryTransport.Plan describe(Connection connection,RunningQuery running,List<RecordQueryKey> values,
                                                      Family family,String quote,String sql) throws SQLException,QueryFailure {
        running.check();
        // Some drivers execute a statement to obtain its metadata. Give them a query that cannot
        // fetch a business row, with all original key predicates and bindings still in place.
        String schemaSql="SELECT * FROM ("+sql+family.rowLimit(1)+") rq_schema WHERE 1=0";
        try (var prepared=connection.prepareStatement(schemaSql)) {
            running.statement.set(prepared);
            try {
                configure(prepared,values,1);
                running.check();
                try (var empty=prepared.executeQuery()) {
                    return BoundedQueryTransport.plan(sql,family,quote,empty.getMetaData());
                }
            } finally {
                running.statement.set(null);
            }
        }
    }

    private static void configure(PreparedStatement statement,List<RecordQueryKey> values,int rows) throws SQLException {
        statement.setQueryTimeout(QUERY_SECONDS);
        statement.setMaxRows(rows);
        statement.setFetchSize(1);
        int position=1;
        for (var value:values) {
            if (value.raw()!=null) value.bind(statement,position++);
        }
    }

    private static List<String> projection(RecordQuerySnapshot snapshot,RecordQuerySnapshot.Side side,
            boolean origin,RecordQuerySnapshot.Sample sample,String type,FieldScope scope) throws QueryFailure {
        List<String> selected;
        if (scope==FieldScope.QUERY) {
            // Each side freezes its complete JDBC output in SQL order, including unconfigured columns.
            selected=side.columns().stream().map(RecordQuerySnapshot.Column::label).toList();
        } else {
            var fields=snapshot.fields();
            if ("4".equals(type)) {
                if (sample.queryFields()==null)
                    throw new QueryFailure("QUERY_FIELDS_UNAVAILABLE","此样本缺少完整的差异字段，仍可查询全部字段");
                fields=fields.stream().filter(field -> field.key() || sample.queryFields().contains(field.name())).toList();
            }
            selected=fields.stream().map(field -> side.column(field,origin).label()).toList();
        }
        if (selected.size()>MAX_COLUMNS) throw tooManyColumns();
        var duplicateLabels = new HashSet<String>();
        var allLabels = new HashSet<String>();
        for (var column : side.columns()) {
            if (!allLabels.add(column.label())) duplicateLabels.add(column.label());
        }
        for (var label : selected) {
            if (duplicateLabels.contains(label))
                throw new QueryFailure("QUERY_SQL_UNSUPPORTED","本次核对SQL的字段别名存在歧义");
        }
        return selected;
    }

    private static Connection open(Database database) throws Exception {
        Class<?> driverClass = Class.forName(database.driver());
        if (!Driver.class.isAssignableFrom(driverClass)) throw new SQLException("Unsupported JDBC driver");
        var driver = (Driver)driverClass.getDeclaredConstructor().newInstance();
        var connection = driver.connect(database.url(),connectionProperties(database));
        if (connection==null) throw new SQLException("JDBC driver did not accept its endpoint");
        return connection;
    }

    private static Properties connectionProperties(Database database) throws Exception {
        var properties = new Properties();
        properties.setProperty("user",database.user());
        String password = database.plaintextPassword();
        if (password!=null) properties.setProperty("password",password);
        String url=database.url().toLowerCase(Locale.ROOT);
        if (url.startsWith("jdbc:postgresql:") || url.startsWith("jdbc:opengauss:") || url.startsWith("jdbc:gaussdb:")) {
            properties.setProperty("connectTimeout","5");
            properties.setProperty("socketTimeout","10");
            properties.setProperty("cancelSignalTimeout","3");
        } else if (url.startsWith("jdbc:mysql:") || url.startsWith("jdbc:gdb:") || url.startsWith("jdbc:gbase:")
            || url.startsWith("jdbc:mariadb:")) {
            properties.setProperty("connectTimeout","5000");
            properties.setProperty("socketTimeout","10000");
            properties.setProperty("useCursorFetch","true");
            properties.setProperty("allowMultiQueries","false");
        } else if (url.startsWith("jdbc:oracle:")) {
            properties.setProperty("oracle.net.CONNECT_TIMEOUT","5000");
            properties.setProperty("oracle.jdbc.ReadTimeout","10000");
        }
        return properties;
    }

    private static void startReadOnly(Connection connection,DatabaseMetaData metadata,Family family,
                                      RunningQuery running) throws QueryFailure {
        try {
            try { connection.setNetworkTimeout(Runnable::run,QUERY_SECONDS*1000); }
            catch (SQLFeatureNotSupportedException | AbstractMethodError ignored) { /* the driver properties still apply */ }
            connection.setAutoCommit(false);
            if (family==Family.H2) {
                // H2 reports the database's actual access mode here; setReadOnly is only a JDBC hint.
                if (!metadata.isReadOnly()) throw readOnlyUnavailable();
                return;
            }
            try (var statement = connection.createStatement()) {
                running.statement.set(statement);
                statement.setQueryTimeout(QUERY_SECONDS);
                try {
                    statement.execute(family==Family.MYSQL?"START TRANSACTION READ ONLY":"SET TRANSACTION READ ONLY");
                    if (family==Family.POSTGRES) statement.execute("SET LOCAL statement_timeout = 10000");
                } finally {
                    running.statement.set(null);
                }
            }
        } catch (SQLTimeoutException failure) {
            throw QueryFailure.timeout();
        } catch (SQLException failure) {
            throw running.timedOut()?QueryFailure.timeout():readOnlyUnavailable();
        }
    }

    private static String buildQuery(DatabaseMetaData metadata,Names names,String quote,
                                     RecordQuerySnapshot.Side side,boolean origin,
                                     List<String> projection,RecordQuerySql.Lookup lookup,
                                     RecordQuerySnapshot.Sample sample,List<RecordQueryKey> values) throws SQLException,QueryFailure {
        String select;
        String from;
        List<String> keyColumns;
        if (lookup==null) {
            select=String.join(",",projection.stream().map(label -> qualified(quote,label)).toList());
            from="("+side.sql()+")";
            keyColumns=sample.keys().stream().map(key -> side.column(key.field(),origin).label()).toList();
        } else {
            var physical = resolvePhysicalTable(metadata,names,lookup,values,quote);
            select=ROW_ALIAS+".*";
            from=physical.sql();
            keyColumns=physical.keys();
        }
        var predicate = new ArrayList<String>();
        for (int i=0;i<keyColumns.size();i++) {
            String column=qualified(quote,keyColumns.get(i));
            predicate.add(column+(values.get(i).raw()==null?" IS NULL":" = ?"));
        }
        return "SELECT "+select+" FROM "+from+" "+ROW_ALIAS+" WHERE "+String.join(" AND ",predicate);
    }

    private record PhysicalTable(String sql,List<String> keys) {}

    private static PhysicalTable resolvePhysicalTable(DatabaseMetaData metadata,Names names,
            RecordQuerySql.Lookup lookup,List<RecordQueryKey> values,String quote) throws SQLException,QueryFailure {
        boolean mysql=names.mysql();
        var identifiers=lookup.table();
        int size=identifiers.size();
        if (mysql && size>2) throw QueryFailure.mappingRequired();

        String catalog=names.catalog();
        String name=names.stored(identifiers.get(size-1));
        String schema=size==1 && !mysql?names.schemaFor(name):null;
        if (size>=2) {
            String qualifier=names.stored(identifiers.get(size-2));
            if (mysql) catalog=qualifier;
            else schema=qualifier;
        }
        if (size==3 && !names.stored(identifiers.get(0)).equals(catalog)) throw QueryFailure.mappingRequired();
        if (mysql?catalog==null:schema==null) throw physicalTableUnavailable();
        String schemaPattern=pattern(metadata,schema);
        String namePattern=pattern(metadata,name);
        int matches=0;
        try (var tables=metadata.getTables(catalog,schemaPattern,namePattern,null)) {
            while (tables.next()) {
                String tableType=tables.getString("TABLE_TYPE");
                if (name.equals(tables.getString("TABLE_NAME"))
                    && (mysql?catalog.equals(tables.getString("TABLE_CAT")):schema.equals(tables.getString("TABLE_SCHEM")))
                    && Set.of("TABLE","BASE TABLE","PARTITIONED TABLE").contains(tableType)) matches++;
            }
        }
        if (matches!=1) throw physicalTableUnavailable();

        var keys=new ArrayList<String>();
        for (var identifier : lookup.keys()) keys.add(names.column(identifier));
        Map<String,RecordQuerySnapshot.Column> physicalColumns=new HashMap<>();
        try (var columns=metadata.getColumns(catalog,schemaPattern,namePattern,null)) {
            int count=0;
            while (columns.next()) {
                if (++count>MAX_COLUMNS) throw tooManyColumns();
                String nameFromDatabase=columns.getString("COLUMN_NAME");
                String key=columnNameKey(nameFromDatabase,mysql);
                if (keys.contains(key)) {
                    var field=new RecordQuerySnapshot.Column(nameFromDatabase,columns.getInt("DATA_TYPE"),columns.getString("TYPE_NAME"));
                    if (physicalColumns.putIfAbsent(key,field)!=null) throw QueryFailure.mappingRequired();
                }
            }
        }
        var actualKeys=new ArrayList<String>();
        for (int i=0;i<keys.size();i++) {
            var physicalColumn=physicalColumns.get(keys.get(i));
            if (physicalColumn==null) throw new QueryFailure("LOOKUP_MAPPING_REQUIRED",
                "已找到主表，但缺少业务键物理列 "+keys.get(i)+"，请检查此侧的主键列映射");
            values.get(i).requireCompatible(physicalColumn);
            actualKeys.add(physicalColumn.label());
        }
        String qualifier=mysql?catalog:schema;
        return new PhysicalTable(identifier(quote,qualifier)+"."+identifier(quote,name),List.copyOf(actualKeys));
    }

    private static String columnNameKey(String name,boolean mysql) {
        return mysql?name.toLowerCase(Locale.ROOT):name;
    }

    private static QueryFailure physicalTableUnavailable() {
        return new QueryFailure("LOOKUP_MAPPING_REQUIRED","在此连接指定的 schema 或搜索路径中未找到可回查的物理主表，请检查表名和 schema");
    }

    private static Names identifierNames(Connection connection,DatabaseMetaData metadata,Family family,RunningQuery running)
            throws SQLException {
        UnaryOperator<String> fold=UnaryOperator.identity();
        if (metadata.storesLowerCaseIdentifiers()) fold=name -> name.toLowerCase(Locale.ROOT);
        else if (metadata.storesUpperCaseIdentifiers()) fold=name -> name.toUpperCase(Locale.ROOT);
        if (family==Family.POSTGRES) {
            // An unqualified reference in the frozen SQL may resolve past current_schema().
            var schemas=new HashMap<String,String>();
            return new Names(fold,false,connection.getCatalog(),null,table -> {
                if (!schemas.containsKey(table)) schemas.put(table,visibleSchema(connection,table,running));
                return schemas.get(table);
            });
        }
        boolean mysql=family==Family.MYSQL;
        return new Names(fold,mysql,connection.getCatalog(),mysql?null:connection.getSchema(),null);
    }

    static String visibleSchema(Connection connection,String table,RunningQuery running) throws SQLException,QueryFailure {
        running.check();
        String sql="""
            SELECT n.nspname, c.relkind
              FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid=c.relnamespace
             WHERE c.relname=? AND pg_catalog.pg_table_is_visible(c.oid)
            """;
        try (var statement=connection.prepareStatement(sql)) {
            running.statement.set(statement);
            try {
                statement.setQueryTimeout(QUERY_SECONDS);
                statement.setMaxRows(2);
                statement.setString(1,table);
                running.check();
                try (var rows=statement.executeQuery()) {
                    if (!rows.next()) return null;
                    String schema=rows.getString(1);
                    String kind=rows.getString(2);
                    // A visible view shadows a table of the same name lower on the path.
                    return ("r".equals(kind) || "p".equals(kind)) && !rows.next()?schema:null;
                }
            } finally {
                running.statement.set(null);
            }
        }
    }

    private static String pattern(DatabaseMetaData metadata,String value) throws SQLException {
        if (value==null) return null;
        String escape=metadata.getSearchStringEscape();
        if (escape==null || escape.isEmpty()) return value;
        return value.replace(escape,escape+escape).replace("_",escape+"_").replace("%",escape+"%");
    }

    private static String qualified(String quote,String identifier) { return ROW_ALIAS+"."+identifier(quote,identifier); }

    private static Side collect(QueryTarget target,RunningQuery running,ResultSet result,
                                BoundedQueryTransport.Plan transport,Set<String> highlights,boolean ignoreCase) throws Exception {
        var columns=transport.columns().stream().map(column -> new Column(column.name(),column.type(),
            highlights.contains(columnNameKey(column.name(),ignoreCase)))).toList();
        int width=columns.size();
        if (result.getMetaData().getColumnCount()!=width+(transport.hasClipFlag()?1:0)) throw queryFailed();
        var rows=new ArrayList<List<String>>();
        char[] cellText=new char[MAX_CELL_BYTES+2];
        int bytes=responseBytes(target,running.sql,running.parameters);
        for (var column:columns) bytes+=40+stringBytes(column.name())+stringBytes(column.type());
        if (bytes>MAX_SIDE_BYTES) throw tooManyColumns();
        boolean truncated=false;
        boolean hasMore=false;
        while (result.next()) {
            running.check();
            if (rows.size()==transport.fetchedRows()-1) {
                hasMore=true;
                truncated|=rows.size()<MAX_ROWS;
                break;
            }
            if (transport.hasClipFlag()) truncated|=result.getInt(width+1)!=0;
            var row=new ArrayList<String>(width);
            bytes+=3;
            for (int i=0;i<width;i++) {
                running.check();
                var cell=cell(result,i+1,transport.jdbcTypes().get(i),cellText,running);
                row.add(cell.value());
                truncated|=cell.truncated();
                bytes+=1+stringBytes(cell.value());
                if (bytes>MAX_SIDE_BYTES) break;
            }
            if (bytes>MAX_SIDE_BYTES) {
                hasMore=true;
                truncated=true;
                break;
            }
            rows.add(Collections.unmodifiableList(row)); // JDBC NULL must stay JSON null.
        }
        return new Side(target.side(),target.databaseId(),target.databaseName(),running.sql,running.parameters,
            List.copyOf(columns),List.copyOf(rows),hasMore,truncated,null,null);
    }

    private record Cell(String value,boolean truncated) {}

    private static Cell cell(ResultSet result,int position,int type,char[] buffer,RunningQuery running)
            throws SQLException,IOException,QueryFailure {
        return switch (type) {
            case Types.BINARY,Types.VARBINARY,Types.LONGVARBINARY,Types.BLOB -> {
                try (var input=result.getBinaryStream(position)) {
                    if (input==null) yield new Cell(null,false);
                    int max=(MAX_CELL_BYTES-2)/2;
                    byte[] value=input.readNBytes(max+1);
                    yield new Cell("0x"+HexFormat.of().formatHex(value,0,Math.min(max,value.length)),value.length>max);
                }
            }
            default -> {
                try (var reader=result.getCharacterStream(position)) {
                    if (reader==null) yield new Cell(null,false);
                    int length=0;
                    int used=0;
                    int end=0;
                    while (length<buffer.length) {
                        running.check();
                        int count=reader.read(buffer,length,Math.min(1024,buffer.length-length));
                        if (count<0) yield new Cell(new String(buffer,0,length),false);
                        if (count==0) throw new IOException("Cell reader made no progress");
                        length+=count;
                        while (end<length) {
                            if (end==length-1 && Character.isHighSurrogate(buffer[end])) break;
                            int point=Character.codePointAt(buffer,end,length);
                            int pointBytes=point<0x80?1:point<0x800?2:point<0x10000?3:4;
                            if (used+pointBytes>MAX_CELL_BYTES)
                                yield new Cell(new String(buffer,0,end),true);
                            used+=pointBytes;
                            end+=Character.charCount(point);
                        }
                    }
                    yield new Cell(new String(buffer,0,end),true);
                }
            }
        };
    }

    private static int responseBytes(QueryTarget target,String sql,List<Parameter> parameters) {
        int bytes=256+stringBytes(target.databaseName())+stringBytes(sql);
        for (var parameter : parameters) bytes+=28+stringBytes(parameter.type())+stringBytes(parameter.value());
        return bytes;
    }

    private static int stringBytes(String value) {
        return value==null?4:JsonStringEncoder.getInstance().quoteAsUTF8(value).length+2;
    }

    private static QueryFailure readOnlyUnavailable() {
        return new QueryFailure("READ_ONLY_UNAVAILABLE","此侧数据库无法建立服务端只读事务");
    }

    private static QueryFailure queryFailed() { return new QueryFailure("QUERY_FAILED","此侧数据库查询失败"); }

}
