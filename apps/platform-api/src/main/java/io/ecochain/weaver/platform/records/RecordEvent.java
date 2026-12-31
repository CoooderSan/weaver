package io.ecochain.weaver.platform.records;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** runId 仅标识可选的来源，事件键在单份档案内唯一。 */
public record RecordEvent(String key, String runId, Payload payload) {
    public RecordEvent {
        requireText(key, "key");
        if (runId != null) requireText(runId, "runId");
        Objects.requireNonNull(payload, "payload");
    }

    public sealed interface Payload permits CalculationReport, Adoption, Actual, Correction, Evidence {}

    /** Caller-defined supporting evidence, scoped to this record or an earlier event.
     * Storing it never grants authority to execute an action. */
    public record Evidence(String referenceKey, String content) implements Payload {
        public Evidence {
            if (referenceKey != null) requireText(referenceKey, "referenceKey");
            requireText(content, "content");
        }
    }

    public sealed interface Source permits Original, Sha256Ref {}

    public record Original(String content) implements Source {
        public Original {
            requireText(content, "content");
        }
    }

    /** 仅保留内容地址，不表示已取得或核验原件。 */
    public record Sha256Ref(String digest) implements Source {
        public Sha256Ref {
            if (digest == null || !digest.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("Expected a lowercase SHA-256 digest");
            }
        }
    }

    public record CandidateRef(String calculationId, String candidateId, String modelVersion) {
        public CandidateRef {
            requireText(calculationId, "calculationId");
            requireText(candidateId, "candidateId");
            requireText(modelVersion, "modelVersion");
        }
    }

    public record Candidate(String candidateId, String prediction, boolean recommended) {
        public Candidate {
            requireText(candidateId, "candidateId");
            requireText(prediction, "prediction");
        }
    }

    public record CalculationReport(String calculationId, String modelVersion, Source source,
                                    List<Candidate> candidates) implements Payload {
        public CalculationReport {
            requireText(calculationId, "calculationId");
            requireText(modelVersion, "modelVersion");
            Objects.requireNonNull(source, "source");
            candidates = List.copyOf(candidates);
            if (candidates.isEmpty()) throw new IllegalArgumentException("Empty report");
            var ids = new HashSet<String>();
            for (var candidate : candidates) {
                if (!ids.add(candidate.candidateId())) {
                    throw new IllegalArgumentException("Duplicate candidate in report");
                }
            }
        }

        CandidateRef ref(Candidate candidate) {
            return new CandidateRef(calculationId, candidate.candidateId(), modelVersion);
        }
    }

    /** 事件键即选择 ID。初次选择不指定前驱，直接决定可不引用计算候选。 */
    public record Adoption(String decision, CandidateRef candidate, String supersedesSelectionId) implements Payload {
        public Adoption(String decision, CandidateRef candidate) {
            this(decision, candidate, null);
        }

        public Adoption {
            requireText(decision, "decision");
            if (supersedesSelectionId != null) requireText(supersedesSelectionId, "supersedesSelectionId");
        }
    }

    public record Actual(String adoptionKey, String result) implements Payload {
        public Actual {
            requireText(adoptionKey, "adoptionKey");
            requireText(result, "result");
        }
    }

    public record Correction(String correctsKey, String result) implements Payload {
        public Correction {
            requireText(correctsKey, "correctsKey");
            requireText(result, "result");
        }
    }

    // 对齐 Ajv 的 ECMAScript 空白集合，包括不换行空格和 BOM
    private static final java.util.regex.Pattern NON_SPACE =
            java.util.regex.Pattern.compile("[^\\p{Z}\\t-\\r\\uFEFF]");

    /**
     * 验证必填文本而不改写原文
     * @param value 可空待校验文本
     * @param field 非空字段名
     * @throws IllegalArgumentException 文本缺失或全为空白
     */
    static void requireText(String value, String field) {
        if (value == null || !NON_SPACE.matcher(value).find()) {
            throw new IllegalArgumentException(field + " is required");
        }
    }
}
