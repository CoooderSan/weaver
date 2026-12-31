package io.ecochain.weaver.platform.application.admission;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.ecochain.weaver.platform.application.ControlPlaneService;
import io.ecochain.weaver.platform.application.publication.AgentHostGateway;
import io.ecochain.weaver.platform.application.remotemcp.RemoteMcpMountService;
import io.ecochain.weaver.platform.application.remotemcp.RemoteMcpServersValidator;
import io.ecochain.weaver.platform.application.security.Authorizer;
import io.ecochain.weaver.platform.application.security.IdentityProvider;
import io.ecochain.weaver.platform.application.security.UserIdentity;
import io.ecochain.weaver.platform.domain.model.AgentVersion;
import io.ecochain.weaver.platform.domain.model.Deployment;
import io.ecochain.weaver.platform.domain.repository.AgentVersionRepository;
import java.net.URI;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The deployment creation service decides which admission path a request takes. These tests pin the
 * two rules that are easy to break: a managed request without an idempotency key names that header,
 * and a malformed configuration is reported as malformed first — with or without the key.
 */
class DeploymentCreationServiceTest {
    private static final String AGENT_DATA = "weaver-agent-data";

    private DeploymentAdmissions admissions;
    private AgentVersionRepository versions;
    private ControlPlaneService legacy;
    private AgentHostGateway hosts;
    private ManagedRuntimeAuthority authority;
    private RemoteMcpMountService remoteMcp;
    private RemoteMcpServersValidator remoteMcpValidator;
    private DeploymentCreationService service;

    private final UUID versionId = UUID.randomUUID();
    private final UUID runtimeId = UUID.randomUUID();
    private final Supplier<UUID> ids = UUID::randomUUID;

    @BeforeEach
    void setUp() {
        admissions = mock(DeploymentAdmissions.class);
        versions = mock(AgentVersionRepository.class);
        legacy = mock(ControlPlaneService.class);
        hosts = mock(AgentHostGateway.class);
        authority = mock(ManagedRuntimeAuthority.class);
        remoteMcp = mock(RemoteMcpMountService.class);
        remoteMcpValidator = mock(RemoteMcpServersValidator.class);
        Authorizer authorizer = mock(Authorizer.class);
        IdentityProvider identities = mock(IdentityProvider.class);
        when(identities.currentIdentity()).thenReturn(new UserIdentity("tester", Set.of("platform-admin")));
        when(remoteMcp.slotsForAdmission(any())).thenReturn(JsonNodeFactory.instance.arrayNode());
        when(remoteMcpValidator.validateAndNormalize(any(), any())).thenReturn(JsonNodeFactory.instance.arrayNode());
        service = new DeploymentCreationService(admissions, versions, legacy, hosts, authority,
                authorizer, identities, ids, remoteMcp, remoteMcpValidator);
    }

    private void givenVersion(String artifactScheme, String manifestKind) {
        when(versions.findById(versionId)).thenReturn(Optional.of(new AgentVersion(versionId, UUID.randomUUID(), "1.0.0",
                URI.create(artifactScheme + ":sha256:" + "a".repeat(64)), "sha256:" + "a".repeat(64),
                "{\"kind\":\"" + manifestKind + "\",\"compositionId\":\"c\",\"runtimeReleaseDigest\":\"sha256:"
                        + "b".repeat(64) + "\"}",
                Instant.now())));
    }

    private static JsonNode policy(String policyId, long timeoutMs, long maxOutputTokens) {
        var node = JsonNodeFactory.instance.objectNode();
        node.put("policyId", policyId);
        node.put("policyVersion", 1);
        node.put("timeoutMs", timeoutMs);
        node.put("maxOutputTokens", maxOutputTokens);
        return node;
    }

    @Test
    void managedDeploymentWithoutIdempotencyKeyNamesTheHeader() {
        givenVersion(AGENT_DATA, "agent-data");
        var configuration = policy("p", 1_000, 100);
        assertThatThrownBy(() -> service.create("d", versionId, runtimeId, configuration, null, null))
                .isInstanceOf(DeploymentAdmissionException.class)
                .extracting(failure -> ((DeploymentAdmissionException) failure).kind())
                .isEqualTo(DeploymentAdmissionException.Kind.IDEMPOTENCY_KEY_REQUIRED);
        verifyNoInteractions(hosts);
        verifyNoInteractions(legacy);
    }

    @Test
    void malformedConfigurationIsReportedBeforeTheMissingKey() {
        givenVersion(AGENT_DATA, "agent-data");
        var empty = JsonNodeFactory.instance.objectNode();
        assertThatThrownBy(() -> service.create("d", versionId, runtimeId, empty, null, null))
                .isInstanceOf(DeploymentAdmissionException.class)
                .extracting(failure -> ((DeploymentAdmissionException) failure).kind())
                .isEqualTo(DeploymentAdmissionException.Kind.INVALID_REQUEST);
    }

    @Test
    void legacyDeploymentStillWorksWithoutTheKey() {
        givenVersion("file", "package");
        var created = new Deployment(UUID.randomUUID(), "d", null, Instant.now());
        when(legacy.createDeployment(anyString(), any(), any(), any(), any())).thenReturn(created);
        var result = service.create("d", versionId, runtimeId, policy("p", 1_000, 100), null, null);
        assertThat(result.created()).isTrue();
        assertThat(result.deployment()).isSameAs(created);
        verify(legacy).createDeployment(anyString(), any(), any(), any(), any());
    }

    @Test
    void replayedRequestReturnsTheEarlierDeploymentWithoutTouchingTheHost() {
        givenVersion(AGENT_DATA, "agent-data");
        var earlier = new Deployment(UUID.randomUUID(), "d", null, Instant.now());
        when(admissions.replay(anyString(), anyString(), any())).thenReturn(Optional.of(earlier));
        var result = service.create("d", versionId, runtimeId, policy("p", 1_000, 100), null, "key");
        assertThat(result.created()).isFalse();
        assertThat(result.deployment()).isSameAs(earlier);
        verifyNoInteractions(hosts);
    }

    @Test
    void approvalIsMatchedByReleaseAndComposition() {
        var manifest = JsonNodeFactory.instance.objectNode()
                .put("runtimeReleaseDigest", "sha256:" + "b".repeat(64)).put("compositionId", "c");
        var other = JsonNodeFactory.instance.objectNode()
                .put("runtimeReleaseDigest", "sha256:" + "f".repeat(64)).put("compositionId", "other");
        var matching = JsonNodeFactory.instance.objectNode()
                .put("runtimeReleaseDigest", "sha256:" + "b".repeat(64)).put("compositionId", "c");
        var catalog = JsonNodeFactory.instance.objectNode();
        catalog.set("compositions", JsonNodeFactory.instance.arrayNode().add(other).add(matching));
        assertThat(DeploymentCreationService.findApproval(catalog, manifest)).isSameAs(matching);
        var empty = JsonNodeFactory.instance.objectNode();
        empty.set("compositions", JsonNodeFactory.instance.arrayNode());
        var failing = org.assertj.core.api.Assertions.catchThrowable(
                () -> DeploymentCreationService.findApproval(empty, manifest));
        assertThat(failing).isInstanceOf(DeploymentAdmissionException.class);
    }

    @Test
    void policyMustFitThePublishedLimits() {
        var published = policy("p", 10_000, 1_000);
        var approval = JsonNodeFactory.instance.objectNode();
        approval.set("policies", JsonNodeFactory.instance.arrayNode().add(published));
        assertThat(DeploymentCreationService.policyAllowed(approval, policy("p", 1_000, 100))).isTrue();
        assertThat(DeploymentCreationService.policyAllowed(approval, policy("p", 20_000, 100))).isFalse();
        assertThat(DeploymentCreationService.policyAllowed(approval, policy("p", 1_000, 2_000))).isFalse();
        assertThat(DeploymentCreationService.policyAllowed(approval, policy("q", 1_000, 100))).isFalse();
        var wrongVersion = policy("p", 1_000, 100);
        ((com.fasterxml.jackson.databind.node.ObjectNode) wrongVersion).put("policyVersion", 2);
        assertThat(DeploymentCreationService.policyAllowed(approval, wrongVersion)).isFalse();
    }

    @Test
    void hostFailuresTranslateToTheirOwnCodes() {
        var notApproved = new io.ecochain.weaver.platform.application.publication.AgentAdmissionException(
                io.ecochain.weaver.platform.application.publication.AgentAdmissionException.Kind.NOT_APPROVED, false);
        var unavailable = new io.ecochain.weaver.platform.application.publication.AgentAdmissionException(
                io.ecochain.weaver.platform.application.publication.AgentAdmissionException.Kind.UNAVAILABLE, true);
        assertThat(DeploymentCreationService.translate(notApproved).kind())
                .isEqualTo(DeploymentAdmissionException.Kind.HOST_NOT_APPROVED);
        assertThat(DeploymentCreationService.translate(unavailable).kind())
                .isEqualTo(DeploymentAdmissionException.Kind.HOST_UNAVAILABLE);
        assertThat(DeploymentCreationService.translate(new IllegalArgumentException("x")).kind())
                .isEqualTo(DeploymentAdmissionException.Kind.INVALID_REQUEST);
    }

    @Test
    void mismatchedSourceIsRefused() {
        givenVersion(AGENT_DATA, "agent-data");
        when(admissions.source(versionId)).thenReturn(new DeploymentAdmissions.Source("{}", "sha256:" + "c".repeat(64),
                runtimeId, "sha256:" + "d".repeat(64), UUID.randomUUID(), null, "declarative"));
        var configuration = policy("p", 1_000, 100);
        assertThatThrownBy(() -> service.create("d", versionId, runtimeId, configuration, null, "key"))
                .isInstanceOf(DeploymentAdmissionException.class)
                .extracting(failure -> ((DeploymentAdmissionException) failure).kind())
                .isEqualTo(DeploymentAdmissionException.Kind.SOURCE_MISMATCH);
    }
}
