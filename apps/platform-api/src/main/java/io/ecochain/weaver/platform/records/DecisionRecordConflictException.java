package io.ecochain.weaver.platform.records;

/** 只将已知的档案写入冲突映射为 409。 */
public final class DecisionRecordConflictException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    DecisionRecordConflictException(String message) {
        super(message);
    }
}
