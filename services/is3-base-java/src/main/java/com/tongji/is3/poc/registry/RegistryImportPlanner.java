package com.tongji.is3.poc.registry;

import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.ObjectRow;
import com.tongji.is3.poc.generated.model.PreviewItemsInner;
import com.tongji.is3.poc.generated.model.PreviewItemsInner.StatusEnum;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

final class RegistryImportPlanner {
    record ObjectEntry(String id, String kind, String name) {}

    record Relation(String child, String parent, Instant start, Instant end) {
        boolean contains(Instant instant) {
            return !instant.isBefore(start) && (end == null || instant.isBefore(end));
        }
    }

    record Catalog(List<ObjectEntry> objects, List<Relation> relations) {
        Map<String, ObjectEntry> objectIndex() {
            var index = new HashMap<String, ObjectEntry>();
            objects.forEach(object -> index.put(object.id(), object));
            return index;
        }

        Map<String, String> parentsAt(Instant instant) {
            var parents = new HashMap<String, String>();
            relations.stream().filter(relation -> relation.contains(instant))
                .forEach(relation -> parents.put(relation.child(), relation.parent()));
            return parents;
        }
    }

    record Evaluation(List<PreviewItemsInner> items, List<ObjectRow> orderedRows) {}

    Evaluation evaluate(List<ObjectRow> rows, Catalog catalog, Instant time) {
        var byObject = new LinkedHashMap<String, List<ObjectRow>>();
        Set<Integer> rowNumbers = new HashSet<>();
        for (ObjectRow row : rows) {
            if (!rowNumbers.add(row.rowNo())) {
                throw invalid("导入行号重复：" + row.rowNo());
            }
            byObject.computeIfAbsent(row.objectId(), key -> new ArrayList<>()).add(row);
        }

        Map<String, ObjectEntry> catalogObjects = catalog.objectIndex();
        Map<String, String> existingParents = catalog.parentsAt(time);
        var proposedParents = new HashMap<>(existingParents);
        var results = new HashMap<String, Status>();
        byObject.forEach((id, occurrences) -> {
            ObjectRow first = occurrences.getFirst();
            if (occurrences.stream().anyMatch(other -> !sameObject(first, other))) {
                results.put(id, new Status(StatusEnum.CONFLICT, "对象标识重复，归属或字段不同"));
            } else {
                proposedParents.put(id, first.parentId());
            }
        });

        for (String cycleMember : findCycles(proposedParents)) {
            if (byObject.containsKey(cycleMember)) {
                results.putIfAbsent(cycleMember, new Status(StatusEnum.CONFLICT, "上级关系形成循环"));
            }
        }

        var readyOrder = new ArrayList<ObjectRow>();
        for (String id : byObject.keySet()) {
            var pending = new ArrayList<ObjectRow>();
            String next = id;
            while (byObject.containsKey(next) && !results.containsKey(next)) {
                ObjectRow row = byObject.get(next).getFirst();
                pending.add(row);
                next = row.parentId();
            }
            for (ObjectRow row : pending.reversed()) {
                String parent = row.parentId();
                Status upstream = results.get(parent);
                Status status;
                if (upstream != null && !upstream.committable()) {
                    status = new Status(StatusEnum.BLOCKED, parent);
                } else if (upstream == null && !catalogObjects.containsKey(parent)) {
                    status = new Status(StatusEnum.MISSING_PARENT, parent);
                } else {
                    ObjectEntry existing = catalogObjects.get(row.objectId());
                    boolean identical = existing != null && row.kind().getValue().equals(RegistryObjectKind.canonical(existing.kind()))
                        && existing.name().equals(row.name()) && parent.equals(existingParents.get(row.objectId()));
                    status = new Status(identical ? StatusEnum.UNCHANGED : StatusEnum.READY, "");
                    readyOrder.add(row);
                }
                results.put(row.objectId(), status);
            }
        }

        var items = new ArrayList<PreviewItemsInner>();
        var encountered = new HashSet<String>();
        for (ObjectRow row : rows) {
            Status status = results.get(row.objectId());
            if (!encountered.add(row.objectId()) && status.committable()) {
                int firstRow = byObject.get(row.objectId()).getFirst().rowNo();
                status = new Status(StatusEnum.UNCHANGED, "与第 " + firstRow + " 行相同");
            }
            items.add(new PreviewItemsInner(row.rowNo(), status.kind(), status.reason()));
        }
        return new Evaluation(items, readyOrder);
    }

    List<Relation> revisedHistory(Catalog catalog, List<ObjectRow> selected, Instant time) {
        var changed = new ArrayList<>(catalog.relations());
        for (ObjectRow row : selected) {
            reviseParent(changed, row.objectId(), row.parentId(), time);
        }
        validateHistory(catalog, changed, time);
        return changed;
    }

    List<Relation> changeParent(Catalog catalog, String objectId, String parentId, Instant time) {
        var changed = new ArrayList<>(catalog.relations());
        reviseParent(changed, objectId, parentId, time);
        validateHistory(catalog, changed, time);
        return changed;
    }

    private void reviseParent(List<Relation> changed, String objectId, String parentId, Instant time) {
        Relation old = changed.stream()
            .filter(relation -> relation.child().equals(objectId) && relation.contains(time))
            .findFirst().orElse(null);
        if (old != null && old.parent().equals(parentId)) return;
        Instant next = changed.stream().filter(relation -> relation.child().equals(objectId))
            .map(Relation::start).filter(start -> start.isAfter(time)).min(Instant::compareTo).orElse(null);
        if (old != null) {
            changed.remove(old);
            if (old.start().isBefore(time)) changed.add(new Relation(old.child(), old.parent(), old.start(), time));
            if (old.end() != null && (next == null || old.end().isBefore(next))) next = old.end();
        }
        if (parentId != null) changed.add(new Relation(objectId, parentId, time, next));
    }

    private void validateHistory(Catalog catalog, List<Relation> changed, Instant time) {
        var changePoints = new TreeSet<Instant>();
        changePoints.add(time);
        for (Relation relation : changed) {
            if (relation.start().isAfter(time)) {
                changePoints.add(relation.start());
            }
            if (relation.end() != null && relation.end().isAfter(time)) {
                changePoints.add(relation.end());
            }
        }
        var proposed = new Catalog(catalog.objects(), changed);
        for (Instant instant : changePoints) {
            if (!findCycles(proposed.parentsAt(instant)).isEmpty()) {
                throw invalid("所选归属在生效区间内会形成循环");
            }
        }
    }

    private Set<String> findCycles(Map<String, String> parents) {
        var visited = new HashSet<String>();
        var inCycles = new HashSet<String>();
        for (String child : parents.keySet()) {
            var path = new LinkedHashSet<String>();
            String next = child;
            while (next != null && !visited.contains(next) && path.add(next)) {
                next = parents.get(next);
            }
            if (next != null && path.contains(next)) {
                boolean inCycle = false;
                for (String member : path) {
                    inCycle |= member.equals(next);
                    if (inCycle) {
                        inCycles.add(member);
                    }
                }
            }
            visited.addAll(path);
        }
        return inCycles;
    }

    private boolean sameObject(ObjectRow first, ObjectRow second) {
        return first.parentId().equals(second.parentId()) && first.kind() == second.kind()
            && first.name().equals(second.name());
    }

    static PlatformException invalid(String message) {
        return new PlatformException(422, "INVALID_IMPORT", message);
    }

    private record Status(StatusEnum kind, String reason) {
        boolean committable() {
            return kind == StatusEnum.READY || kind == StatusEnum.UNCHANGED;
        }
    }
}
