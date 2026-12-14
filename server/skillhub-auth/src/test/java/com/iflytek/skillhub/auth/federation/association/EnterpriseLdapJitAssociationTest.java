package com.iflytek.skillhub.auth.federation.association;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.iflytek.skillhub.auth.federation.core.EnterpriseIdentitySecurityEventRecorder;
import com.iflytek.skillhub.auth.federation.core.ExternalIdentityCoordinate;
import com.iflytek.skillhub.auth.federation.core.IdentityAssertion;
import com.iflytek.skillhub.auth.federation.core.IdentityCoreActivation;
import com.iflytek.skillhub.auth.federation.core.IdentityCoreMode;
import com.iflytek.skillhub.auth.federation.core.IdentityCorrelationStage;
import com.iflytek.skillhub.auth.federation.core.SubjectRef;
import com.iflytek.skillhub.auth.federation.core.SubjectType;
import com.iflytek.skillhub.domain.event.NamespaceEnrollmentIdentityEvent;
import com.iflytek.skillhub.domain.event.UserActivatedEvent;
import com.iflytek.skillhub.domain.namespace.GlobalNamespaceMembershipService;
import com.iflytek.skillhub.domain.organization.MembershipSourceType;
import com.iflytek.skillhub.domain.organization.Organization;
import com.iflytek.skillhub.domain.organization.OrganizationDomainRepository;
import com.iflytek.skillhub.domain.organization.OrganizationMembership;
import com.iflytek.skillhub.domain.organization.OrganizationMembershipRepository;
import com.iflytek.skillhub.domain.organization.OrganizationRepository;
import com.iflytek.skillhub.domain.organization.OrganizationStatus;
import com.iflytek.skillhub.domain.user.UserAccount;
import com.iflytek.skillhub.domain.user.UserAccountRepository;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class EnterpriseLdapJitAssociationTest {

    private static final String ORGANIZATION = "org-1";
    private static final String CONNECTION = "connection-1";
    private static final String SUBJECT = "c1b2a3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d";
    private static final Instant NOW = Instant.parse("2026-12-07T10:30:00Z");
    private static final String JIT_SOURCE_ID = "jit:DR4qCDPHbrU6XznCqVL9bvh6z5tKY4vtk0hWUXGEQbo";

    private final IdentityCoreActivation activation = mock(IdentityCoreActivation.class);
    private final ExternalIdentityRepository bindings = mock(ExternalIdentityRepository.class);
    private final PreProvisionedLoginSubjectRepository claims = mock(PreProvisionedLoginSubjectRepository.class);
    private final OrganizationMembershipRepository memberships = mock(OrganizationMembershipRepository.class);
    private final OrganizationRepository organizations = mock(OrganizationRepository.class);
    private final Organization organization = mock(Organization.class);
    private final UserAccountRepository accounts = mock(UserAccountRepository.class);
    private final GlobalNamespaceMembershipService namespace = mock(GlobalNamespaceMembershipService.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final Runnable authority = mock(Runnable.class);
    private final EnterpriseIdentityAssociationService service = new EnterpriseIdentityAssociationService(
            activation, bindings, claims, mock(OrganizationDomainRepository.class), memberships,
            organizations, accounts, namespace, events, transactions,
            Clock.fixed(NOW, ZoneOffset.UTC), mock(EnterpriseIdentitySecurityEventRecorder.class));

    @BeforeEach
    void prepareActiveOrganization() {
        when(transactions.getTransaction(any())).thenAnswer(invocation -> new SimpleTransactionStatus());
        when(activation.modeFor(Optional.of(ORGANIZATION))).thenReturn(IdentityCoreMode.ACTIVE);
        when(organizations.findByIdForUpdate(ORGANIZATION)).thenReturn(Optional.of(organization));
        when(organization.getStatus()).thenReturn(OrganizationStatus.ACTIVE);
        when(organizations.findById(ORGANIZATION)).thenReturn(Optional.of(organization));
        when(accounts.save(any())).thenAnswer(call -> call.getArgument(0));
        when(memberships.save(any())).thenAnswer(call -> call.getArgument(0));
        when(bindings.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));
    }

    @Test
    void provisionsJitMembershipAndBindingForVerifiedLdapAssertion() {
        IdentityAssertion ldap = ldapAssertion();

        EnterpriseIdentityAssociation association = service.associateLdapWithJitAuthorityCheck(
                ldap, "alice@example.com", authority);

        assertThat(association.stage()).isEqualTo(IdentityCorrelationStage.JIT_PROVISIONING);
        assertThat(association.accountCreated()).isTrue();
        verify(authority).run();
        verify(claims, never()).saveAndFlush(any());

        ArgumentCaptor<OrganizationMembership> savedMembership = ArgumentCaptor.forClass(OrganizationMembership.class);
        verify(memberships, org.mockito.Mockito.times(2)).save(savedMembership.capture());
        OrganizationMembership membership = savedMembership.getAllValues().getLast();
        assertThat(membership.getSourceType()).isEqualTo(MembershipSourceType.JIT);
        assertThat(membership.getSourceId()).isEqualTo(JIT_SOURCE_ID);
        assertThat(membership.getDisplayName()).isEqualTo("Alice Example");
        assertThat(membership.getPrimaryEmail()).isNull();
        assertThat(membership.getStatus()).isEqualTo(com.iflytek.skillhub.domain.organization.OrganizationMembershipStatus.ACTIVE);
        assertThat(membership.getUserId()).isEqualTo(association.userId());

        ArgumentCaptor<UserAccount> savedAccount = ArgumentCaptor.forClass(UserAccount.class);
        verify(accounts).save(savedAccount.capture());
        assertThat(savedAccount.getValue().getEmail()).isNull();
        assertThat(savedAccount.getValue().getDisplayName()).isEqualTo("Alice Example");

        ArgumentCaptor<ExternalIdentity> savedBinding = ArgumentCaptor.forClass(ExternalIdentity.class);
        verify(bindings).saveAndFlush(savedBinding.capture());
        assertThat(savedBinding.getValue().getUserId()).isEqualTo(association.userId());
        assertThat(savedBinding.getValue().coordinate()).isEqualTo(ExternalIdentityCoordinate.from(ldap));

        verify(namespace).ensureMember(association.userId());
        verify(events).publishEvent(new UserActivatedEvent(association.userId(), "alice", null));
        // LDAP is a first-login registration type, so default namespace enrollment is not triggered.
        verify(events, never()).publishEvent(any(NamespaceEnrollmentIdentityEvent.EnterpriseBinding.class));
        verify(accounts, never()).findByEmailIgnoreCase(any());
    }

    @Test
    void doesNotFailWhenADirectoryEmailAccountAlreadyExistsBecauseJitIgnoresUnverifiedEmail() {
        IdentityAssertion ldap = ldapAssertion();
        when(accounts.findByEmailIgnoreCase("alice@example.com"))
                .thenReturn(Optional.of(new UserAccount("existing-user", "Existing", "alice@example.com", null)));
        when(accounts.save(any())).thenAnswer(call -> call.getArgument(0));

        var association = service.associateLdapWithJitAuthorityCheck(ldap, "alice@example.com", authority);

        assertThat(association.accountCreated()).isTrue();
        assertThat(association.userId()).isNotEqualTo("existing-user");
        verify(accounts, never()).findByEmailIgnoreCase(any());
    }

    @Test
    void legacyLdapAssociationRemainsFailClosedForUnmatchedAssertion() {
        IdentityAssertion ldap = ldapAssertion();

        assertThatThrownBy(() -> service.associateLdapWithAuthorityCheck(ldap, "alice@example.com", authority))
                .isInstanceOfSatisfying(EnterpriseIdentityAssociationException.class,
                        failure -> assertThat(failure.getFailure())
                                .isEqualTo(EnterpriseIdentityAssociationFailure.NO_SAFE_MATCH));
        verify(accounts, never()).save(any());
        verify(memberships, never()).save(any());
        verify(bindings, never()).saveAndFlush(any());
        verifyNoInteractions(namespace, events);
    }

    @Test
    void jitRefusesInactiveOrganizationAndCreatesNothing() {
        when(organization.getStatus()).thenReturn(OrganizationStatus.SUSPENDED);

        assertThatThrownBy(() -> service.associateLdapWithJitAuthorityCheck(
                ldapAssertion(), "alice@example.com", authority))
                .isInstanceOfSatisfying(EnterpriseIdentityAssociationException.class,
                        failure -> assertThat(failure.getFailure())
                                .isEqualTo(EnterpriseIdentityAssociationFailure.NO_SAFE_MATCH));
        verify(accounts, never()).save(any());
        verify(memberships, never()).save(any());
        verify(bindings, never()).saveAndFlush(any());
        verify(authority).run();
        verifyNoInteractions(namespace, events);
    }

    @Test
    void jitStillRequiresLdapSubjectType() {
        IdentityAssertion oidc = new IdentityAssertion(Optional.of(ORGANIZATION), CONNECTION,
                URI.create("https://idp.example.com"), new SubjectRef(SubjectType.OIDC, SUBJECT),
                Optional.empty(), Optional.of("alice"), Optional.of("Alice Example"), Optional.empty(),
                Set.of(), NOW, Map.of());

        assertThatThrownBy(() -> service.associateLdapWithJitAuthorityCheck(oidc, null, authority))
                .isInstanceOfSatisfying(EnterpriseIdentityAssociationException.class,
                        failure -> assertThat(failure.getFailure())
                                .isEqualTo(EnterpriseIdentityAssociationFailure.NO_SAFE_MATCH));
        verifyNoInteractions(accounts, memberships, bindings, namespace, events, transactions);
    }

    @Test
    void jitConsumesAnExistingPreProvisionedClaimInsteadOfCreatingANewAccount() {
        IdentityAssertion ldap = ldapAssertion();
        ExternalIdentityCoordinate coordinate = ExternalIdentityCoordinate.from(ldap);
        OrganizationMembership pending = OrganizationMembership.provisioned(ORGANIZATION,
                MembershipSourceType.MANUAL, "pending", "Alice Example", null, NOW);
        PreProvisionedLoginSubject claim = PreProvisionedLoginSubject.directoryFirstLogin(
                ORGANIZATION, pending.getId(), coordinate, NOW);
        when(claims.findByCoordinate(coordinate)).thenReturn(Optional.of(claim));
        when(memberships.findByOrganizationIdAndId(ORGANIZATION, pending.getId())).thenReturn(Optional.of(pending));

        var association = service.associateLdapWithJitAuthorityCheck(ldap, "alice@example.com", authority);

        assertThat(association.stage()).isEqualTo(IdentityCorrelationStage.PRE_PROVISIONED_SUBJECT);
        assertThat(association.membershipId()).isEqualTo(pending.getId());
        assertThat(claim.isConsumed()).isTrue();
        verify(memberships, org.mockito.Mockito.times(1)).save(pending);
        assertThat(pending.getSourceType()).isEqualTo(MembershipSourceType.MANUAL);
        assertThat(pending.getPrimaryEmail()).isNull();
    }

    @Test
    void jitRetriesAfterConcurrentInsertConflictAndRechecksAuthority() {
        IdentityAssertion ldap = ldapAssertion();
        ExternalIdentityCoordinate coordinate = ExternalIdentityCoordinate.from(ldap);
        when(bindings.findByCoordinate(coordinate))
                .thenReturn(Optional.empty(), Optional.of(ExternalIdentity.bind(coordinate, "existing-user", NOW)));
        when(bindings.saveAndFlush(any()))
                .thenThrow(new DataIntegrityViolationException("fixture conflict"))
                .thenAnswer(call -> call.getArgument(0));
        when(accounts.findById("existing-user")).thenReturn(Optional.of(
                new UserAccount("existing-user", "Existing", null, null)));
        var activeMembership = OrganizationMembership.provisioned(ORGANIZATION, MembershipSourceType.MANUAL,
                "existing", "Existing", null, NOW);
        activeMembership.activate("existing-user", NOW);
        when(memberships.findCurrentByOrganizationIdAndUserId(ORGANIZATION, "existing-user"))
                .thenReturn(Optional.of(activeMembership));

        var association = service.associateLdapWithJitAuthorityCheck(ldap, "alice@example.com", authority);

        assertThat(association.stage()).isEqualTo(IdentityCorrelationStage.EXACT_BINDING);
        assertThat(association.userId()).isEqualTo("existing-user");
        verify(authority, org.mockito.Mockito.times(2)).run();
        verify(transactions, org.mockito.Mockito.times(1)).rollback(any());
    }

    private static IdentityAssertion ldapAssertion() {
        return new IdentityAssertion(Optional.of(ORGANIZATION), CONNECTION,
                URI.create("https://idp.example.com"), new SubjectRef(new SubjectType("ldap_entry_uuid"), SUBJECT),
                Optional.empty(), Optional.of("alice"), Optional.of("Alice Example"), Optional.empty(),
                Set.of(), NOW, Map.of());
    }
}
