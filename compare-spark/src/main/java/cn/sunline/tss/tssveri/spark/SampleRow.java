package cn.sunline.tss.tssveri.spark;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.spark.sql.Row;

import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Bounded display values; all comparison happens before this projection. */
public class SampleRow implements Serializable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int RAW_KEY_BYTES=16*1024;
    private static final int QUERY_FIELD_BYTES=64*1024;
    public String key;
    public String type;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String duplicateSide;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Long duplicateOriginCount;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Long duplicateDestinationCount;

    String duplicateSideMarker() {
        if (!"5".equals(type)) return null;
        return "origin".equals(duplicateSide) ? "DUP_ORIGIN" : "DUP_DESTINATION";
    }

    public List<FieldValue> fields = new ArrayList<>();
    public boolean truncated;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Boolean rawKeysAvailable;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public List<KeyValue> keys;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Boolean queryFieldsAvailable;
    public List<String> queryFields;

    public SampleRow() {}
    public static class FieldValue implements Serializable {
        public String name;
        public String label;
        public String originValue;
        public String destinationValue;
        public FieldValue() {}
        FieldValue(String name,String label,String a,String b) { this.name=name;this.label=label;originValue=a;destinationValue=b; }
    }
    public static class KeyValue implements Serializable {
        public String name;
        public String label;
        public String value;
        public String originRawValue;
        public String destinationRawValue;
        public KeyValue() {}
        KeyValue(String name,String label,String value,String originRawValue,String destinationRawValue) {
            this.name=name;this.label=label;this.value=value;this.originRawValue=originRawValue;this.destinationRawValue=destinationRawValue;
        }
    }

    /** Configured field order is shared by the canonical key and both row value arrays. */
    record Projection(List<String> names,List<String> labels,List<Integer> keyPositions) {
        static Projection from(List<Row> fields) {
            var names=new ArrayList<String>(fields.size());
            var labels=new ArrayList<String>(fields.size());
            var keyPositions=new ArrayList<Integer>();
            for(int index=0;index<fields.size();index++) {
                Row field=fields.get(index);
                String name=field.getAs("FIELD_NAME");
                names.add(name);
                labels.add(fieldLabel(name,field.getAs("FIELD_MEMO")));
                if("1".equals(field.getAs("FIELD_INDEX_FLAG"))) keyPositions.add(index);
            }
            return new Projection(names,labels,keyPositions);
        }

        SampleRow sample(String type,CountedRow origin,CountedRow destination,List<String> different) {
            String key=(origin==null?destination:origin).businessKey;
            String[] a=origin==null?null:origin.values;
            String[] b=destination==null?null:destination.values;
            SampleRow row=of(key,type,names,labels,a,b,different);
            if ("5".equals(type)) {
                var member = origin == null ? destination : origin;
                row.duplicateSide = origin == null ? "destination" : "origin";
                row.duplicateOriginCount = member.duplicateOriginCount;
                row.duplicateDestinationCount = member.duplicateDestinationCount;
            }
            try {
                if(!keyPositions.isEmpty()) fillKeys(row,a,b);
            } catch(JsonProcessingException e) {
                throw new IllegalArgumentException("样本核对键无法解析",e);
            }
            if("4".equals(type)) {
                row.queryFieldsAvailable=queryFieldsFit(different);
                if(row.queryFieldsAvailable) row.queryFields=new ArrayList<>(different);
            }
            return row;
        }

        private void fillKeys(SampleRow row,String[] a,String[] b) throws JsonProcessingException {
            var canonical=JSON.readTree(row.key);
            row.rawKeysAvailable=rawKeysFit(a,b);
            row.keys=new ArrayList<>(keyPositions.size());
            for(int index=0;index<keyPositions.size();index++) {
                int position=keyPositions.get(index);
                row.keys.add(new KeyValue(names.get(position),labels.get(position),canonical.get(index).textValue(),
                    row.rawKeysAvailable?value(a,position):null,row.rawKeysAvailable?value(b,position):null));
            }
        }

        private boolean rawKeysFit(String[] a,String[] b) {
            int remaining=RAW_KEY_BYTES;
            for(int position:keyPositions) {
                remaining=consumeBytes(value(a,position),remaining);
                remaining=consumeBytes(value(b,position),remaining);
                if(remaining<0) return false;
            }
            return true;
        }
    }

    private static boolean queryFieldsFit(List<String> different) {
        int remaining=QUERY_FIELD_BYTES;
        for(String name:different) {
            remaining=consumeBytes(name,remaining);
            if(remaining<0) return false;
        }
        return true;
    }

    private static int consumeBytes(String raw,int remaining) {
        if(raw==null) return remaining;
        if(raw.length()>remaining) return -1;
        return remaining-raw.getBytes(StandardCharsets.UTF_8).length;
    }

    private static String value(String[] values,int index) { return values==null?null:values[index]; }

    static String fieldLabel(String name,String memo) { return memo==null||memo.isBlank()?name:memo.trim(); }

    static String keyValue(String value,String fieldType) {
        if(value==null) return null;
        String trimmed=value.trim();
        if(trimmed.isEmpty()) return trimmed;
        return "2".equals(fieldType) ? new java.math.BigDecimal(trimmed).stripTrailingZeros().toPlainString() : trimmed;
    }
    static String key(List<String> values) {
        try { return JSON.writeValueAsString(values); }
        catch(JsonProcessingException e) { throw new IllegalArgumentException("核对键无法编码",e); }
    }
    static SampleRow of(String key,String type,List<String> names,String[] a,String[] b,List<String> different) {
        return of(key,type,names,names,a,b,different);
    }
    static SampleRow of(String key,String type,List<String> names,List<String> labels,String[] a,String[] b,List<String> different) {
        if(key.length()>1000) throw new IllegalArgumentException("核对键超过1000字符，无法保存结果");
        if(names.size()!=labels.size()) throw new IllegalArgumentException("字段名称和中文名称数量不一致");
        SampleRow row=new SampleRow();row.key=key;row.type=type;
        int remaining=8192;
        for(int i=0;i<names.size();i++) {
            if("4".equals(type) && !different.contains(names.get(i))) continue;
            String label=fieldLabel(names.get(i),labels.get(i));
            if(label.length()>80) {label=clip(label,80);row.truncated=true;}
            if(row.fields.size()>=200 || remaining<names.get(i).length()+label.length()+2) { row.truncated=true;break; }
            remaining-=names.get(i).length()+label.length();
            String av=a==null?null:a[i],bv=b==null?null:b[i];
            String ac=clip(av,Math.min(1024,remaining));remaining-=ac==null?0:ac.length();
            String bc=clip(bv,Math.min(1024,remaining));remaining-=bc==null?0:bc.length();
            if(!Objects.equals(av,ac)||!Objects.equals(bv,bc)) row.truncated=true;
            row.fields.add(new FieldValue(names.get(i),label,ac,bc));
        }
        return row;
    }
    private static String clip(String value,int max) {
        if(value==null || value.length()<=max) return value;
        // Do not split a UTF-16 surrogate pair.
        int end=max;
        if(end>0 && Character.isHighSurrogate(value.charAt(end-1))) end--;
        return value.substring(0,end);
    }
    String json() throws JsonProcessingException { return JSON.writeValueAsString(this); }
}
