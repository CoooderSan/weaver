package io.ecochain.weaver.platform.application.publication;

import com.fasterxml.jackson.databind.node.TextNode;
import io.ecochain.weaver.platform.application.ResourceNotFoundException;
import io.ecochain.weaver.platform.application.security.Authorizer;
import io.ecochain.weaver.platform.application.security.IdentityProvider;
import io.ecochain.weaver.platform.domain.repository.PlatformRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.util.UUID;

@Service
public class PublicationService {
    private final PublicationRepository publications;
    private final AgentHostGateway hosts;
    private final PlatformRepository platform;
    private final Authorizer authorizer;
    private final IdentityProvider identities;

    public PublicationService(PublicationRepository publications, AgentHostGateway hosts, PlatformRepository platform,
                              Authorizer authorizer, IdentityProvider identities) {
        this.publications = publications; this.hosts = hosts; this.platform = platform;
        this.authorizer = authorizer; this.identities = identities;
    }

    /** NEVER prevents accidental caller transactions from enclosing a Host network exchange. */
    @Transactional(propagation = Propagation.NEVER)
    public PublicationRepository.Result publish(UUID agentId, String key, String body) {
        authorizer.require("create", "agent-version", agentId.toString());
        String principal;
        try {
            PublicationRequest.text(TextNode.valueOf(key), 255);
            principal = PublicationRequest.text(TextNode.valueOf(identities.currentIdentity().subject()), 255);
        } catch (IllegalArgumentException failure) {
            throw new PublicationException(PublicationException.Kind.INVALID_REQUEST);
        }
        PublicationRequest request = PublicationRequest.parse(agentId, body);
        var replay = publications.replay(principal, key, request.requestHash());
        if (replay.isPresent()) return new PublicationRepository.Result(false, replay.get());
        platform.findAgent(agentId).orElseThrow(() -> new ResourceNotFoundException("agent"));
        platform.findRuntime(request.runtimeId()).orElseThrow(() -> new ResourceNotFoundException("runtime"));
        PublicationRequest.Approved approved;
        try {
            approved = request.approve(hosts.catalog(request.runtimeId()));
        } catch (AgentAdmissionException | PublicationException failure) {
            // A concurrent successful request can commit while this caller's Host read fails.
            replay = publications.replay(principal, key, request.requestHash());
            if (replay.isPresent()) return new PublicationRepository.Result(false, replay.get());
            if (failure instanceof PublicationException publication) throw publication;
            throw new PublicationException(((AgentAdmissionException) failure).kind() == AgentAdmissionException.Kind.NOT_APPROVED
                    ? PublicationException.Kind.HOST_NOT_APPROVED : PublicationException.Kind.HOST_UNAVAILABLE);
        }
        return publications.create(principal, key, agentId, request, approved);
    }
}
