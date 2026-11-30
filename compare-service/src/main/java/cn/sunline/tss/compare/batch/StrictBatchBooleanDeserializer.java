package cn.sunline.tss.compare.batch;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;

import java.io.IOException;

public final class StrictBatchBooleanDeserializer extends StdDeserializer<Boolean> {
    public StrictBatchBooleanDeserializer() { super(Boolean.class); }

    @Override
    public Boolean deserialize(JsonParser parser, DeserializationContext context) throws IOException {
        if (!parser.hasToken(JsonToken.VALUE_TRUE) && !parser.hasToken(JsonToken.VALUE_FALSE)) {
            return context.reportInputMismatch(Boolean.class, "沿用配置连接标志必须为JSON布尔值");
        }
        return parser.getBooleanValue();
    }
}
