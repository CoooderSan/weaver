package io.ecochain.weaver.platform.records;

import java.sql.SQLException;
import java.util.List;

/** 每次操作只使用平台已授权的业务系统范围。 */
public interface DecisionRecordStore {
    record IndexEntry(String id, long eventCount, long reportCount, long adoptionCount,
                      long actualCount, long correctionCount, long evidenceCount) {}

    DecisionRecord create(String businessSystemId, String id, String input, String assumptions, String runId)
            throws SQLException;
    DecisionRecord read(String businessSystemId, String id) throws SQLException;
    boolean append(String businessSystemId, String id, RecordEvent event) throws SQLException;
    List<DecisionRecord> find(String businessSystemId, DecisionRecord.CandidateFilter filter) throws SQLException;

    /** 按 UTF-8 字节升序读取轻量索引，after 为排他的原始档案 ID。 */
    List<IndexEntry> index(String businessSystemId, String after, String evidenceKey, int fetchSize) throws SQLException;
}
