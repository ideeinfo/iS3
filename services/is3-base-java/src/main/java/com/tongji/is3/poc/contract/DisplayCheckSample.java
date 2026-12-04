package com.tongji.is3.poc.contract;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

// OpenAPI Generator loses the null variant when it extracts this nested request schema.
public record DisplayCheckSample(
    @JsonProperty(value = "simulationTime", required = true) @NotNull OffsetDateTime simulationTime,
    @JsonProperty(value = "objectId", required = true) @NotNull @Size(min = 1) String objectId,
    @JsonProperty(value = "displayValue", required = true) BigDecimal displayValue,
    @JsonProperty(value = "unit", required = true) @NotNull @Size(min = 1) String unit,
    @Min(1) Integer row,
    @Min(1) Integer col,
    @Min(1) Integer node
) {}
