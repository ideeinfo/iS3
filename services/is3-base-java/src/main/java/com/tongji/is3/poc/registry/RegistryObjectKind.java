package com.tongji.is3.poc.registry;

import com.tongji.is3.poc.generated.model.ObjectRow;

public final class RegistryObjectKind {
    private RegistryObjectKind() {}

    public static String canonical(String kind) {
        return "monitor_point".equals(kind) ? ObjectRow.KindEnum.POINT.getValue() : kind;
    }

    public static boolean isPoint(String kind) {
        return ObjectRow.KindEnum.POINT.getValue().equals(canonical(kind));
    }
}
