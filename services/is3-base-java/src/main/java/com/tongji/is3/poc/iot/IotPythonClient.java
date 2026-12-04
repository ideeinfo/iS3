package com.tongji.is3.poc.iot;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.UnifyIotTwinBindingResultPythonDispatchSnakeCase;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.OffsetDateTime;

@Component
public class IotPythonClient {
    private final RestClient http;

    public IotPythonClient(@Value("${IOT_PY_SERVICE_URL:http://127.0.0.1:28382}") String url) {
        var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(2)).build();
        var requests = new JdkClientHttpRequestFactory(client);
        requests.setReadTimeout(Duration.ofSeconds(4));
        http = RestClient.builder().baseUrl(url).requestFactory(requests).build();
    }

    Conversion convert(ConversionRequest request) {
        return post("/internal/v1/telemetry/convert", request, Conversion.class);
    }

    void validateDispatch(UnifyIotTwinBindingResultPythonDispatchSnakeCase request) {
        var reply = post("/internal/v1/twin-bindings/validate", request,
            UnifyIotTwinBindingResultPythonDispatchSnakeCase.class);
        if (!request.gatewayId().equals(reply.gatewayId()) || !request.deviceId().equals(reply.deviceId())
            || !request.channelCode().equals(reply.channelCode()) || !request.pointId().equals(reply.pointId())
            || request.siteMode() != reply.siteMode() || !equalDecimals(request.unitFactor(), reply.unitFactor())) {
            throw unavailable();
        }
    }

    private static boolean equalDecimals(BigDecimal first, BigDecimal second) {
        return first == null ? second == null : second != null && first.compareTo(second) == 0;
    }

    private <T> T post(String path, Object body, Class<T> type) {
        try {
            T result = http.post().uri(path).body(body).retrieve().body(type);
            if (result == null) {
                throw unavailable();
            }
            return result;
        } catch (RestClientResponseException exception) {
            if (exception.getStatusCode().value() == 409) {
                throw new PlatformException(409, "VERSION_CONFLICT", "同序号报文的原始值不一致");
            }
            if (exception.getStatusCode().value() == 422) {
                throw new PlatformException(422, "INVALID_TELEMETRY", "报文或物联配置不符合要求");
            }
            throw unavailable();
        } catch (RestClientException exception) {
            throw unavailable();
        }
    }

    private static PlatformException unavailable() {
        return new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "暂时无法连接物联管控服务");
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record ConversionRequest(String field, BigDecimal factor, BigDecimal offset,
                                    @JsonFormat(shape = JsonFormat.Shape.STRING) OffsetDateTime sampledAt,
                                    JsonNode rawPayload,
                                    @JsonFormat(shape = JsonFormat.Shape.STRING) OffsetDateTime latestSampledAt,
                                    String sameKey) {}

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Conversion(String outcome, BigDecimal rawValue, BigDecimal valueSi) {}
}
