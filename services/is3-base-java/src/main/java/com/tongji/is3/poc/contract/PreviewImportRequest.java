package com.tongji.is3.poc.contract;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.ObjectCodec;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.tongji.is3.poc.generated.model.ObjectRow;
import com.tongji.is3.poc.generated.model.PreviewImportRequestOneOf;
import com.tongji.is3.poc.generated.model.PreviewImportRequestOneOf1;
import com.tongji.is3.poc.generated.model.PreviewImportRequestOneOf1SourceRowsInner;
import com.tongji.is3.poc.generated.model.PreviewImportRequestOneOf1TemplateRef;
import jakarta.validation.Valid;

import java.io.IOException;
import java.util.List;

// The two OpenAPI branches have no discriminator field. Match by the complete property set.
@JsonDeserialize(using = PreviewImportRequest.Deserializer.class)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PreviewImportRequest(
    List<@Valid ObjectRow> rows,
    @Valid PreviewImportRequestOneOf1TemplateRef templateRef,
    List<@Valid PreviewImportRequestOneOf1SourceRowsInner> sourceRows
) {
    public PreviewImportRequest {
        boolean rawRows = rows != null && templateRef == null && sourceRows == null;
        boolean templateRows = rows == null && templateRef != null && sourceRows != null;
        if (!rawRows && !templateRows) {
            throw new IllegalArgumentException("Expected rows or templateRef and sourceRows");
        }
        rows = rows == null ? null : List.copyOf(rows);
        sourceRows = sourceRows == null ? null : List.copyOf(sourceRows);
    }

    public static final class Deserializer extends JsonDeserializer<PreviewImportRequest> {
        @Override
        public PreviewImportRequest deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            ObjectCodec codec = parser.getCodec();
            JsonNode body = codec.readTree(parser);
            if (body.isObject() && body.size() == 1 && isObjectArray(body.path("rows"))) {
                var request = codec.treeToValue(body, PreviewImportRequestOneOf.class);
                return new PreviewImportRequest(request.rows(), null, null);
            }
            if (body.isObject() && body.size() == 2
                && body.path("templateRef").isObject() && isObjectArray(body.path("sourceRows"))) {
                var request = codec.treeToValue(body, PreviewImportRequestOneOf1.class);
                return new PreviewImportRequest(null, request.templateRef(), request.sourceRows());
            }
            return context.reportInputMismatch(PreviewImportRequest.class,
                "Expected an object containing either rows or templateRef and sourceRows");
        }

        private boolean isObjectArray(JsonNode node) {
            if (!node.isArray()) {
                return false;
            }
            for (JsonNode row : node) {
                if (!row.isObject()) {
                    return false;
                }
            }
            return true;
        }
    }
}
