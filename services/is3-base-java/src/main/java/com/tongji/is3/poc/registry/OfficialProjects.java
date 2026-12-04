package com.tongji.is3.poc.registry;

import java.util.Arrays;
import java.util.Optional;

public enum OfficialProjects {
    SHATIN("PRJ-SHATIN", "water", "Hong Kong Sha Tin Flood Protection Demonstration", "DEMO-Z", 5.0),
    BRIDGE("PRJ-BRIDGE", "bridge", "Urban Bridge Structural Health Monitoring", "LOCAL-Z", null),
    SIPING("PRJ-SIPING", "energy", "Tongji Siping Campus Building Energy", "LOCAL-Z", null);

    private final String id;
    private final String caseId;
    private final String nameEn;
    private final String verticalDatum;
    private final Double cellSizeM;

    OfficialProjects(String id, String caseId, String nameEn, String verticalDatum, Double cellSizeM) {
        this.id = id;
        this.caseId = caseId;
        this.nameEn = nameEn;
        this.verticalDatum = verticalDatum;
        this.cellSizeM = cellSizeM;
    }

    public String id() {
        return id;
    }

    public static Optional<OfficialProjects> forId(String id) {
        return Arrays.stream(values()).filter(project -> project.id.equals(id)).findFirst();
    }

    String caseId() {
        return caseId;
    }

    String nameEn() {
        return nameEn;
    }

    String verticalDatum() {
        return verticalDatum;
    }

    Double cellSizeM() {
        return cellSizeM;
    }
}
