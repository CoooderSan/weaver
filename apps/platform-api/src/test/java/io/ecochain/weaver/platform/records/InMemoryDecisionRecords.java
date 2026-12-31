package io.ecochain.weaver.platform.records;

import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;

import io.ecochain.weaver.platform.records.DecisionRecord.CandidateFilter;

import static java.nio.charset.StandardCharsets.UTF_8;

/** 本地适配器。业务系统标识应由平台从已授权的调用上下文取得。 */
public final class InMemoryDecisionRecords implements DecisionRecordStore {
    private record Key(String businessSystemId, String recordId) {}

    private final Map<Key, DecisionRecord> records = new LinkedHashMap<>();

    public synchronized DecisionRecord create(String businessSystemId, String recordId, String input,
                                              String assumptions, String runId) {
        var record = new DecisionRecord(businessSystemId, recordId, input, assumptions, runId, List.of());
        if (records.putIfAbsent(new Key(businessSystemId, recordId), record) != null) {
            throw new DecisionRecordConflictException("Record already exists");
        }
        return record;
    }

    public synchronized DecisionRecord read(String businessSystemId, String recordId) {
        var record = records.get(new Key(businessSystemId, recordId));
        if (record == null) throw new NoSuchElementException("Record not found");
        return record;
    }

    /** 首次追加返回 true，完全相同的重投返回 false，冲突时保持原快照。 */
    public synchronized boolean append(String businessSystemId, String recordId, RecordEvent event) {
        var current = read(businessSystemId, recordId);
        var updated = current.append(event);
        if (updated == current) return false;
        records.put(new Key(businessSystemId, recordId), updated);
        return true;
    }

    public synchronized List<DecisionRecord> find(String businessSystemId, CandidateFilter filter) {
        RecordEvent.requireText(businessSystemId, "businessSystemId");
        Objects.requireNonNull(filter, "filter");
        return records.values().stream()
                .filter(record -> record.businessSystemId().equals(businessSystemId))
                .filter(record -> record.matches(filter)).toList();
    }

    @Override
    public synchronized List<IndexEntry> index(String system, String after, String evidenceKey, int fetchSize) {
        RecordEvent.requireText(system, "system");
        Comparator<String> order = (a, b) -> Arrays.compareUnsigned(a.getBytes(UTF_8), b.getBytes(UTF_8));
        return records.values().stream()
                .filter(record -> record.businessSystemId().equals(system))
                .filter(record -> after == null || order.compare(record.id(), after) > 0)
                .filter(record -> evidenceKey == null || record.events().stream().anyMatch(event ->
                        event.key().equals(evidenceKey) && event.payload() instanceof RecordEvent.Evidence))
                .sorted(Comparator.comparing(DecisionRecord::id, order))
                .limit(fetchSize)
                .map(InMemoryDecisionRecords::entry).toList();
    }

    private static IndexEntry entry(DecisionRecord record) {
        long reports = 0, adoptions = 0, actuals = 0, corrections = 0, evidence = 0;
        for (var event : record.events()) {
            switch (event.payload()) {
                case RecordEvent.CalculationReport ignored -> reports++;
                case RecordEvent.Adoption ignored -> adoptions++;
                case RecordEvent.Actual ignored -> actuals++;
                case RecordEvent.Correction ignored -> corrections++;
                case RecordEvent.Evidence ignored -> evidence++;
            }
        }
        return new IndexEntry(record.id(), record.events().size(), reports, adoptions, actuals, corrections, evidence);
    }
}
