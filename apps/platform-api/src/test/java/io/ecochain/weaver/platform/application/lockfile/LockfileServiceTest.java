package io.ecochain.weaver.platform.application.lockfile;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.domain.model.LockBuildStatus;
import io.ecochain.weaver.platform.domain.model.LockContribution;
import io.ecochain.weaver.platform.domain.model.LockEventRecord;
import io.ecochain.weaver.platform.domain.model.LockEventType;
import io.ecochain.weaver.platform.domain.model.LockFailureCode;
import io.ecochain.weaver.platform.domain.model.LockSourceKind;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * T1/T3/T4/T5 状态机：失败不落版本、同 digest 不发号、漂移补 lock.changed
 */
class LockfileServiceTest {
    private static final Instant NOW = Instant.parse("2026-11-09T12:00:00Z");
    private LockfileRepositoryStub lockfiles;
    private LockfileService service;

    @BeforeEach
    void setUp() {
        lockfiles = new LockfileRepositoryStub();
        service = new LockfileService(lockfiles, Clock.fixed(NOW, ZoneOffset.UTC), new ObjectMapper());
    }

    @Test
    void registerChangesDigestOnceAndSkipsUnchangedReplay() {
        LockfileApi.ContributionResponse first = service.register(platform("v1", "foo", "1.0.0", "sha512-a"));
        assertThat(first.created()).isTrue();
        assertThat(first.stateChanged()).isTrue();
        assertThat(service.events(0).items()).extracting(LockfileApi.EventResponse::event)
                .containsExactly("lock.changed");
        LockfileApi.ContributionResponse replay = service.register(platform("v1", "foo", "1.0.0", "sha512-a"));
        assertThat(replay.created()).isFalse();
        assertThat(replay.stateChanged()).isFalse();
        assertThat(service.events(0).items()).hasSize(1);
        LockfileApi.ContributionResponse sameDigestNewSource = service.register(agent("v1", "foo", "1.0.0", "sha512-a"));
        assertThat(sameDigestNewSource.created()).isTrue();
        assertThat(sameDigestNewSource.stateChanged()).isFalse();
        assertThat(service.events(0).items()).hasSize(1);
    }

    @Test
    void failedCallbackDoesNotInsertVersionAndKeepsLastReady() {
        service.register(platform("v1", "foo", "1.0.0", "sha512-a"));
        String digest = service.latest().stateDigest();
        LockfileApi.BuildResponse failed = service.reportBuild(new LockfileApi.BuildCallback(
                digest, LockBuildStatus.FAILED, null, LockFailureCode.BUILD_FAILED));
        assertThat(failed.lockVersion()).isNull();
        assertThat(failed.status()).isEqualTo("failed");
        assertThat(lockfiles.versionCount()).isZero();
        LockfileApi.LatestResponse latest = service.latest();
        assertThat(latest.status()).isEqualTo("failed");
        assertThat(latest.lockVersion()).isNull();
        assertThat(latest.lastReadyLockVersion()).isNull();
        assertThat(latest.stateDigest()).isEqualTo(digest);
        assertThat(latest.content()).isEqualTo(lockfiles.findState().orElseThrow().content());
        assertThat(latest.lastFailureCode()).isEqualTo("BUILD_FAILED");
        assertThat(latest.buildAttempts()).isEqualTo(1);
    }

    @Test
    void successAssignsMonotonicVersionAndReplayReusesIt() {
        service.register(platform("v1", "foo", "1.0.0", "sha512-a"));
        String digest = service.latest().stateDigest();
        String image = LockfileFixtures.imageRef('a');
        LockfileApi.BuildResponse first = service.reportBuild(new LockfileApi.BuildCallback(
                digest, LockBuildStatus.READY, image, null));
        assertThat(first.lockVersion()).isEqualTo(1L);
        assertThat(first.status()).isEqualTo("ready");
        LockfileApi.LatestResponse latest = service.latest();
        assertThat(latest.lockVersion()).isEqualTo(1L);
        assertThat(latest.lastReadyLockVersion()).isEqualTo(1L);
        assertThat(latest.content()).doesNotContain("pnpm install");
        LockfileApi.BuildResponse replay = service.reportBuild(new LockfileApi.BuildCallback(
                digest, LockBuildStatus.READY, image, null));
        assertThat(replay.lockVersion()).isEqualTo(1L);
        assertThat(lockfiles.versionCount()).isEqualTo(1);
        assertThat(service.events(0).items()).extracting(LockfileApi.EventResponse::event)
                .containsExactly("lock.changed", "lock.updated");
    }

    @Test
    void driftStoresHistoryWithoutPublishingAndNudgesPendingTarget() {
        service.register(platform("v1", "foo", "1.0.0", "sha512-a"));
        String s1 = service.latest().stateDigest();
        service.register(agent("v1", "bar", "2.0.0", "sha512-b"));
        String s2 = service.latest().stateDigest();
        assertThat(s2).isNotEqualTo(s1);
        LockfileApi.BuildResponse ready = service.reportBuild(new LockfileApi.BuildCallback(
                s1, LockBuildStatus.READY, LockfileFixtures.imageRef('b'), null));
        assertThat(ready.lockVersion()).isEqualTo(1L);
        assertThat(ready.stateDigest()).isEqualTo(s1);
        LockfileApi.LatestResponse latest = service.latest();
        assertThat(latest.stateDigest()).isEqualTo(s2);
        assertThat(latest.lockVersion()).isNull();
        assertThat(latest.lastReadyLockVersion()).isNull();
        assertThat(latest.status()).isEqualTo("pending");
        assertThat(service.events(0).items()).extracting(LockfileApi.EventResponse::event)
                .containsExactly("lock.changed", "lock.changed", "lock.changed");
        assertThat(service.events(0).items().get(2).stateDigest()).isEqualTo(s2);
        assertThat(service.version(1).stateDigest()).isEqualTo(s1);
    }

    @Test
    void lateSuccessDoesNotReopenFailedTargetOrResetAttempts() {
        String old = service.register(platform("v1", "foo", "1.0.0", "sha512-a")).stateDigest();
        String current = service.register(agent("v1", "bar", "1.0.0", "sha512-b")).stateDigest();
        for (int attempt = 0; attempt < 3; attempt++) {
            service.reportBuild(new LockfileApi.BuildCallback(current, LockBuildStatus.FAILED, null, LockFailureCode.PUSH_FAILED));
        }
        var before = service.latest();
        var events = service.events(0);
        service.reportBuild(new LockfileApi.BuildCallback(old, LockBuildStatus.READY, LockfileFixtures.imageRef('a'), null));
        assertThat(service.latest()).isEqualTo(before);
        assertThat(service.events(0)).isEqualTo(events);
        assertThat(service.version(1).stateDigest()).isEqualTo(old);
    }

    @Test
    void unknownDigestIsRejectedAndImmutableVersionConflicts() {
        service.register(platform("v1", "foo", "1.0.0", "sha512-a"));
        LockfileApi.BuildCallback unknown = new LockfileApi.BuildCallback(
                "sha256:" + "c".repeat(64), LockBuildStatus.FAILED, null, LockFailureCode.PUSH_FAILED);
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> service.reportBuild(unknown))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.DIGEST_MISMATCH);
        LockfileApi.ContributionCommand clash = platform("v1", "foo", "1.0.1", "sha512-z");
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> service.register(clash))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.VERSION_IMMUTABLE);
        assertThat(lockfiles.listEventsAfter(0)).extracting(LockEventRecord::type)
                .containsExactly(LockEventType.CHANGED);
    }

    /**
     * 非法游标与发号查询直接 400，避免把 0/-1 当成历史版本
     */
    @Test
    void versionAndEventsRejectNonPositiveCursors() {
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> service.version(0))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.INVALID_REQUEST);
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> service.events(-1))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.INVALID_REQUEST);
    }

    /**
     * 过期 digest 失败不影响当前 S2，也不落 lock_version
     */
    @Test
    void staleDigestFailureDoesNotChangeCurrentState() {
        service.register(platform("v1", "foo", "1.0.0", "sha512-a"));
        String s1 = service.latest().stateDigest();
        service.register(agent("v1", "bar", "2.0.0", "sha512-b"));
        String s2 = service.latest().stateDigest();
        LockfileApi.BuildResponse stale = service.reportBuild(new LockfileApi.BuildCallback(
                s1, LockBuildStatus.FAILED, null, LockFailureCode.BUILD_FAILED));
        assertThat(stale.lockVersion()).isNull();
        assertThat(stale.status()).isEqualTo("failed");
        assertThat(service.latest().stateDigest()).isEqualTo(s2);
        assertThat(service.latest().status()).isEqualTo("pending");
        assertThat(lockfiles.versionCount()).isZero();
    }

    /**
     * insert 失败后再读：同 digest 幂等，不同 digest 视为版本不可变
     */
    @Test
    void concurrentInsertReplayIsIdempotentOrImmutable() {
        service.register(platform("v1", "foo", "1.0.0", "sha512-a"));
        LockfileApi.ContributionCommand command = platform("v9", "foo", "1.0.0", "sha512-a");
        lockfiles.arrangeConcurrentInsert(new LockContribution(
                command.sourceKind(), command.sourceId(), command.version(),
                command.lockfileText(), command.contributionDigest(), NOW));
        LockfileApi.ContributionResponse replay = service.register(command);
        assertThat(replay.created()).isFalse();
        assertThat(replay.stateChanged()).isFalse();
        LockfileApi.ContributionCommand clash = platform("v10", "foo", "1.0.1", "sha512-z");
        lockfiles.arrangeConcurrentInsert(new LockContribution(
                clash.sourceKind(), clash.sourceId(), clash.version(),
                clash.lockfileText(), "sha256:" + "d".repeat(64), NOW));
        assertThatExceptionOfType(LockfileException.class)
                .isThrownBy(() -> service.register(clash))
                .extracting(LockfileException::kind)
                .isEqualTo(LockfileException.Kind.VERSION_IMMUTABLE);
    }

    /**
     * T1：连续注册只构建 latest 一次；多版本主名保留先登记者
     */
    @Test
    void consecutiveRegistersBuildLatestOnceAndKeepFirstRegisteredPrimary() {
        service.register(platform("v1", "foo", "1.0.0", "sha512-a"));
        service.register(agent("v1", "foo", "2.0.0", "sha512-b"));
        LockfileApi.LatestResponse pending = service.latest();
        assertThat(pending.lockVersion()).isNull();
        assertThat(pending.status()).isEqualTo("pending");
        assertThat(pending.content()).contains("specifier: 1.0.0");
        assertThat(pending.content()).contains("foo__2.0.0");
        LockfileApi.BuildResponse ready = service.reportBuild(new LockfileApi.BuildCallback(
                pending.stateDigest(), LockBuildStatus.READY, LockfileFixtures.imageRef('c'), null));
        assertThat(ready.lockVersion()).isEqualTo(1L);
        assertThat(lockfiles.versionCount()).isEqualTo(1);
        LockfileApi.LatestResponse latest = service.latest();
        assertThat(latest.lockVersion()).isEqualTo(1L);
        assertThat(latest.lastReadyLockVersion()).isEqualTo(1L);
        assertThat(service.events(0).items()).extracting(LockfileApi.EventResponse::event)
                .containsExactly("lock.changed", "lock.changed", "lock.updated");
    }

    /**
     * T3：失败不落新版本，lastReadyLockVersion 保持失败前 ready
     */
    @Test
    void failedCallbackKeepsPriorReadyVersion() {
        service.register(platform("v1", "foo", "1.0.0", "sha512-a"));
        String s1 = service.latest().stateDigest();
        service.reportBuild(new LockfileApi.BuildCallback(
                s1, LockBuildStatus.READY, LockfileFixtures.imageRef('a'), null));
        service.register(agent("v1", "bar", "2.0.0", "sha512-b"));
        String s2 = service.latest().stateDigest();
        LockfileApi.BuildResponse failed = service.reportBuild(new LockfileApi.BuildCallback(
                s2, LockBuildStatus.FAILED, null, LockFailureCode.PUSH_FAILED));
        assertThat(failed.lockVersion()).isNull();
        assertThat(lockfiles.versionCount()).isEqualTo(1);
        LockfileApi.LatestResponse latest = service.latest();
        assertThat(latest.status()).isEqualTo("failed");
        assertThat(latest.lockVersion()).isNull();
        assertThat(latest.lastReadyLockVersion()).isEqualTo(1L);
        assertThat(latest.stateDigest()).isEqualTo(s2);
        assertThat(latest.lastFailureCode()).isEqualTo("PUSH_FAILED");
    }

    @Test
    void exhaustedRetriesStayFailedWithoutNewChangedEvent() {
        service.register(platform("v1", "foo", "1.0.0", "sha512-a"));
        String digest = service.latest().stateDigest();
        for (int attempt = 1; attempt <= 3; attempt++) {
            service.reportBuild(new LockfileApi.BuildCallback(
                    digest, LockBuildStatus.FAILED, null, LockFailureCode.PUSH_FAILED));
        }
        int eventsAfterExhaustion = service.events(0).items().size();
        service.reportBuild(new LockfileApi.BuildCallback(
                digest, LockBuildStatus.FAILED, null, LockFailureCode.PUSH_FAILED));
        assertThat(service.latest().buildAttempts()).isEqualTo(3);
        assertThat(service.events(0).items()).hasSize(eventsAfterExhaustion);
        assertThat(lockfiles.versionCount()).isZero();
    }

    @Test
    void repeatedFailureFromOperatorAndBuilderConsumesOneAttempt() {
        String state = service.register(platform("v1", "foo", "1.0.0", "sha512-a")).stateDigest();
        var failure = new LockfileApi.BuildCallback(state, LockBuildStatus.FAILED, null,
                LockFailureCode.BUILD_FAILED, 0);
        service.reportBuild(failure);
        service.reportBuild(failure);
        assertThat(service.latest().buildAttempts()).isEqualTo(1);
        assertThat(service.events(0).items()).hasSize(2);
        service.reportBuild(new LockfileApi.BuildCallback(state, LockBuildStatus.FAILED, null,
                LockFailureCode.PUSH_FAILED, 1));
        service.reportBuild(failure);
        assertThat(service.latest().buildAttempts()).isEqualTo(2);
        assertThat(service.latest().lastFailureCode()).isEqualTo("PUSH_FAILED");
    }

    @Test
    void reselectingPreviouslyBuiltUnionUsesExistingReleaseAfterRollback() {
        var a = service.register(platform("v1", "foo", "1.0.0", "sha512-a"));
        service.reportBuild(new LockfileApi.BuildCallback(a.stateDigest(), LockBuildStatus.READY,
                LockfileFixtures.imageRef('a'), null));
        var previous = lockfiles.findState().orElseThrow();
        var b = service.register(agent("v1", "bar", "2.0.0", "sha512-b"));
        service.reportBuild(new LockfileApi.BuildCallback(b.stateDigest(), LockBuildStatus.READY,
                LockfileFixtures.imageRef('b'), null));
        lockfiles.upsertState(previous);
        service.register(agent("v2", "bar", "2.0.0", "sha512-b"));
        assertThat(service.latest().status()).isEqualTo("ready");
        assertThat(service.latest().lockVersion()).isEqualTo(2L);
        assertThat(lockfiles.versionCount()).isEqualTo(2);
        assertThat(service.events(0).items().getLast().event()).isEqualTo("lock.updated");
    }

    private static LockfileApi.ContributionCommand platform(String version, String name, String pkgVersion, String integrity) {
        String yaml = LockfileFixtures.singlePackage(name, pkgVersion, integrity);
        return new LockfileApi.ContributionCommand(LockSourceKind.PLATFORM, "weaver-root", version, yaml,
                LockDigest.of(PnpmLockDocuments.parse(yaml)));
    }

    private static LockfileApi.ContributionCommand agent(String version, String name, String pkgVersion, String integrity) {
        String yaml = LockfileFixtures.singlePackage(name, pkgVersion, integrity);
        return new LockfileApi.ContributionCommand(LockSourceKind.AGENT_VERSION, "agent-one", version, yaml,
                LockDigest.of(PnpmLockDocuments.parse(yaml)));
    }
}
