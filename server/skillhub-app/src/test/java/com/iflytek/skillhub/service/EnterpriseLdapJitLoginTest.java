package com.iflytek.skillhub.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.iflytek.skillhub.auth.connection.ldap.LdapAccessProperties;
import com.iflytek.skillhub.auth.connection.ldap.LdapConnectionConfiguration;
import com.iflytek.skillhub.auth.connection.ldap.LdapDirectoryClient;
import com.iflytek.skillhub.auth.connection.ldap.LdapDirectoryException;
import com.iflytek.skillhub.auth.connection.ldap.LdapDirectoryIdentity;
import com.iflytek.skillhub.auth.connection.ldap.LdapDirectoryType;
import com.iflytek.skillhub.auth.connection.persistence.LoginConnectionRepository;
import com.iflytek.skillhub.auth.exception.AuthFlowException;
import com.iflytek.skillhub.auth.federation.association.EnterpriseIdentityAssociation;
import com.iflytek.skillhub.auth.federation.association.EnterpriseIdentityAssociationException;
import com.iflytek.skillhub.auth.federation.association.EnterpriseIdentityAssociationFailure;
import com.iflytek.skillhub.auth.federation.association.EnterpriseIdentityAssociationService;
import com.iflytek.skillhub.auth.federation.association.ExternalIdentity;
import com.iflytek.skillhub.auth.federation.association.ExternalIdentityRepository;
import com.iflytek.skillhub.auth.federation.core.ExternalIdentityCoordinate;
import com.iflytek.skillhub.auth.federation.core.IdentityAssertion;
import com.iflytek.skillhub.auth.federation.core.IdentityCorrelationStage;
import com.iflytek.skillhub.auth.federation.core.SubjectRef;
import com.iflytek.skillhub.auth.federation.core.SubjectType;
import com.iflytek.skillhub.auth.local.LocalAuthService;
import com.iflytek.skillhub.auth.rbac.PlatformPrincipal;
import com.iflytek.skillhub.auth.repository.UserRoleBindingRepository;
import com.iflytek.skillhub.auth.session.IdentitySessionOriginService;
import com.iflytek.skillhub.auth.session.PlatformSessionService;
import com.iflytek.skillhub.domain.organization.Organization;
import com.iflytek.skillhub.domain.organization.OrganizationMembership;
import com.iflytek.skillhub.domain.organization.OrganizationMembershipRepository;
import com.iflytek.skillhub.domain.organization.OrganizationMembershipStatus;
import com.iflytek.skillhub.domain.organization.OrganizationRepository;
import com.iflytek.skillhub.domain.organization.OrganizationStatus;
import com.iflytek.skillhub.domain.shared.exception.DomainNotFoundException;
import com.iflytek.skillhub.domain.user.UserAccount;
import com.iflytek.skillhub.domain.user.UserAccountRepository;
import com.iflytek.skillhub.domain.user.UserStatus;
import com.iflytek.skillhub.security.AuthFailureThrottleService;
import com.iflytek.skillhub.service.EnterpriseLdapConnectionService.ActiveConnection;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.transaction.PlatformTransactionManager;

class EnterpriseLdapJitLoginTest {
    private static final String ORG = "org-1";
    private static final String CONNECTION = "directory-1";
    private static final String USER = "user-1";
    private static final String SUBJECT = "c1b2a3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d";
    private static final String LDAP_PASSWORD = "directory-password-proof";
    private static final String SERVICE_PASSWORD = "service-password-proof";
    private static final Instant NOW = Instant.parse("2026-12-07T10:00:00Z");
    private static final LdapConnectionConfiguration OPENLDAP = new LdapConnectionConfiguration(
            "directory", "ldaps://directory.example", LdapDirectoryType.OPENLDAP,
            "ou=people,dc=example,dc=org", null, "cn=reader,dc=example,dc=org");
    private static final ActiveConnection SNAPSHOT = new ActiveConnection(
            ORG, CONNECTION, "revision-1", "public-handle", "Company directory", OPENLDAP, 1L);
    private static final ActiveConnection LEGACY_SNAPSHOT = new ActiveConnection(
            ORG, CONNECTION, "revision-1", "public-handle", "Company directory", null, 1L);

    private final EnterpriseLdapConnectionService connections = mock(EnterpriseLdapConnectionService.class);
    private final LdapDirectoryClient directory = mock(LdapDirectoryClient.class);
    private final LdapRoleSyncService roleSync = mock(LdapRoleSyncService.class);
    private final EnterpriseIdentityAssociationService associations = mock(EnterpriseIdentityAssociationService.class);
    private final OrganizationRepository organizations = mock(OrganizationRepository.class);
    private final OrganizationMembershipRepository memberships = mock(OrganizationMembershipRepository.class);
    private final UserAccountRepository accounts = mock(UserAccountRepository.class);
    private final ExternalIdentityRepository identities = mock(ExternalIdentityRepository.class);
    private final UserRoleBindingRepository roles = mock(UserRoleBindingRepository.class);
    private final PlatformSessionService sessions = mock(PlatformSessionService.class);
    private final IdentitySessionOriginService origins = mock(IdentitySessionOriginService.class);
    private final AuthFailureThrottleService throttle = mock(AuthFailureThrottleService.class);
    private final LdapAccessProperties access = new LdapAccessProperties();
    private final Organization organization = mock(Organization.class);
    private EnterpriseLdapAuthService service;

    @BeforeEach
    void setUp() {
        access.setEnabled(true);
        access.setSelfLinkEnabled(true);
        access.setJitProvisioningEnabled(true);
        access.setAllowedOrganizations(Set.of("acme"));
        var beans = new StaticListableBeanFactory(Map.of("enterpriseIdentityAssociationService", associations));
        service = new EnterpriseLdapAuthService(connections, mock(LoginConnectionRepository.class), access, directory,
                roleSync, beans.getBeanProvider(EnterpriseIdentityAssociationService.class), identities,
                organizations, memberships, accounts, roles, sessions, origins, mock(LocalAuthService.class),
                throttle, mock(StringRedisTemplate.class), new ObjectMapper().registerModule(new JavaTimeModule()),
                mock(PlatformTransactionManager.class), Clock.fixed(NOW, ZoneOffset.UTC),
                new SkillWebUrls("https://skills.example/portal/"));

        when(organization.getSlug()).thenReturn("acme");
        when(organization.getStatus()).thenReturn(OrganizationStatus.ACTIVE);
        when(organizations.findById(ORG)).thenReturn(Optional.of(organization));
        when(connections.requireActive(SNAPSHOT.publicHandle())).thenReturn(SNAPSHOT);
        when(connections.secret(SNAPSHOT)).thenReturn(SERVICE_PASSWORD);
        when(connections.coordinate(SNAPSHOT, SUBJECT)).thenReturn(new ExternalIdentityCoordinate(Optional.of(ORG),
                CONNECTION, URI.create("urn:skillhub:ldap:directory"),
                new SubjectRef(new SubjectType("ldap_entry_uuid"), SUBJECT)));
        when(directory.authenticate(OPENLDAP, SERVICE_PASSWORD, "alice", LDAP_PASSWORD)).thenReturn(
                new LdapDirectoryIdentity(SUBJECT, "alice", "Alice Example", "alice@example.org"));
    }

    @Test
    void allowlistedOpenLdapUserIsProvisionedJustInTimeAndGetsASession() {
        when(associations.associateLdapWithJitAuthorityCheck(any(), eq("alice@example.org"), any()))
                .thenReturn(new EnterpriseIdentityAssociation("identity", USER, "member-1",
                        IdentityCorrelationStage.JIT_PROVISIONING, true));
        prepareSession(USER, "member-1", true);

        var request = new MockHttpServletRequest();
        String target = service.login(SNAPSHOT.publicHandle(), "alice", LDAP_PASSWORD,
                "/skills/acme/shared?tab=readme", "127.0.0.1", request);

        assertThat(target).isEqualTo("/skills/acme/shared?tab=readme");
        var assertion = ArgumentCaptor.forClass(IdentityAssertion.class);
        var check = ArgumentCaptor.forClass(Runnable.class);
        verify(associations).associateLdapWithJitAuthorityCheck(assertion.capture(), eq("alice@example.org"),
                check.capture());
        assertThat(assertion.getValue().email()).isEmpty();
        assertThat(assertion.getValue().loginName()).contains("alice");
        assertThat(assertion.getValue().displayName()).contains("Alice Example");
        assertThat(assertion.getValue().subject().type().value()).isEqualTo("ldap_entry_uuid");
        assertThat(assertion.getValue().subject().value()).isEqualTo(SUBJECT);
        assertThat(assertion.getValue().organizationId()).contains(ORG);
        check.getValue().run();
        verify(connections, org.mockito.Mockito.atLeastOnce()).lockCurrent(SNAPSHOT);
        verify(associations, never()).associateLdapWithAuthorityCheck(any(), any(), any());
        verify(throttle).resetIdentifier("enterprise-ldap", "public-handle:alice");
        verify(roleSync).sync(eq(USER), eq(OPENLDAP), any(), eq("alice"));
        var order = org.mockito.Mockito.inOrder(roleSync, roles);
        order.verify(roleSync).sync(eq(USER), eq(OPENLDAP), any(), eq("alice"));
        order.verify(roles).findByUserId(USER);
        verify(sessions).establishSession(any(PlatformPrincipal.class), eq(request));
        verify(origins).recordLdap(eq(request.getSession().getId()), eq(USER), eq(organization),
                any(OrganizationMembership.class), eq(CONNECTION), eq("revision-1"),
                any(EnterpriseIdentityAssociation.class));
    }

    @Test
    void unknownDirectoryUserIsRejectedWithoutAssociationOrSession() {
        when(directory.authenticate(OPENLDAP, SERVICE_PASSWORD, "alice", LDAP_PASSWORD))
                .thenThrow(new LdapDirectoryException(LdapDirectoryException.Reason.INVALID_CREDENTIALS));

        assertLoginUnavailable("alice", LDAP_PASSWORD);

        verifyNoInteractions(associations, sessions, origins, accounts, memberships, identities);
        verify(throttle).recordFailure(eq("enterprise-ldap"), eq("public-handle:alice"), eq("127.0.0.1"));
    }

    @Test
    void wrongPasswordIsRejectedWithoutAssociationOrSession() {
        when(directory.authenticate(OPENLDAP, SERVICE_PASSWORD, "alice", "wrong-proof"))
                .thenThrow(new LdapDirectoryException(LdapDirectoryException.Reason.INVALID_CREDENTIALS));

        assertLoginUnavailable("alice", "wrong-proof");

        verifyNoInteractions(associations, sessions, origins);
        verify(throttle).recordFailure(eq("enterprise-ldap"), eq("public-handle:alice"), eq("127.0.0.1"));
    }

    @Test
    void disabledJitFallsBackToLegacyAssociationAndMapsMissingLinkToConflict() {
        access.setJitProvisioningEnabled(false);
        when(associations.associateLdapWithAuthorityCheck(any(), eq("alice@example.org"), any()))
                .thenThrow(new EnterpriseIdentityAssociationException(
                        EnterpriseIdentityAssociationFailure.EXPLICIT_LINK_REQUIRED));

        assertThatThrownBy(() -> service.login(SNAPSHOT.publicHandle(), "alice", LDAP_PASSWORD,
                "/skills/acme/shared", "127.0.0.1", new MockHttpServletRequest()))
                .isInstanceOfSatisfying(AuthFlowException.class, failure -> {
                    assertThat(failure.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(failure.getMessageCode()).isEqualTo("error.auth.enterprise.ldapLinkRequired");
                });

        verify(associations).associateLdapWithAuthorityCheck(any(), eq("alice@example.org"), any());
        verify(associations, never()).associateLdapWithJitAuthorityCheck(any(), any(), any());
        verifyNoInteractions(sessions, origins, accounts, memberships, identities);
    }

    @Test
    void legacyPathIsKeptWhenConnectionConfigurationIsMissing() {
        when(connections.requireActive(SNAPSHOT.publicHandle())).thenReturn(LEGACY_SNAPSHOT);
        when(connections.secret(LEGACY_SNAPSHOT)).thenReturn(SERVICE_PASSWORD);
        when(connections.coordinate(LEGACY_SNAPSHOT, SUBJECT)).thenReturn(new ExternalIdentityCoordinate(Optional.of(ORG),
                CONNECTION, URI.create("urn:skillhub:ldap:directory"),
                new SubjectRef(new SubjectType("ldap_entry_uuid"), SUBJECT)));
        when(directory.authenticate(null, SERVICE_PASSWORD, "alice", LDAP_PASSWORD)).thenReturn(
                new LdapDirectoryIdentity(SUBJECT, "alice", "Alice Example", "alice@example.org"));
        when(associations.associateLdapWithAuthorityCheck(any(), eq("alice@example.org"), any()))
                .thenThrow(new EnterpriseIdentityAssociationException(
                        EnterpriseIdentityAssociationFailure.EXPLICIT_LINK_REQUIRED));

        assertThatThrownBy(() -> service.login(SNAPSHOT.publicHandle(), "alice", LDAP_PASSWORD,
                "/skills/acme/shared", "127.0.0.1", new MockHttpServletRequest()))
                .isInstanceOfSatisfying(AuthFlowException.class,
                        failure -> assertThat(failure.getMessageCode()).isEqualTo("error.auth.enterprise.ldapLinkRequired"));

        verify(associations).associateLdapWithAuthorityCheck(any(), eq("alice@example.org"), any());
        verify(associations, never()).associateLdapWithJitAuthorityCheck(any(), any(), any());
    }

    @Test
    void activeDirectoryConnectionNeverUsesJitEvenWhenFlagIsOn() {
        var adConfiguration = new LdapConnectionConfiguration("directory", "ldaps://directory.example",
                LdapDirectoryType.ACTIVE_DIRECTORY, "ou=people,dc=example,dc=org", null, "cn=reader,dc=example,dc=org");
        ActiveConnection ad = new ActiveConnection(ORG, CONNECTION, "revision-1", "public-handle",
                "Company directory", adConfiguration, 1L);
        when(connections.requireActive(SNAPSHOT.publicHandle())).thenReturn(ad);
        when(connections.secret(ad)).thenReturn(SERVICE_PASSWORD);
        when(connections.coordinate(ad, SUBJECT)).thenReturn(new ExternalIdentityCoordinate(Optional.of(ORG),
                CONNECTION, URI.create("urn:skillhub:ldap:directory"),
                new SubjectRef(new SubjectType("ad_object_guid"), SUBJECT)));
        when(directory.authenticate(adConfiguration, SERVICE_PASSWORD, "alice", LDAP_PASSWORD)).thenReturn(
                new LdapDirectoryIdentity(SUBJECT, "alice", "Alice Example", "alice@example.org"));
        when(associations.associateLdapWithAuthorityCheck(any(), eq("alice@example.org"), any()))
                .thenThrow(new EnterpriseIdentityAssociationException(
                        EnterpriseIdentityAssociationFailure.EXPLICIT_LINK_REQUIRED));

        assertThatThrownBy(() -> service.login(SNAPSHOT.publicHandle(), "alice", LDAP_PASSWORD,
                "/skills/acme/shared", "127.0.0.1", new MockHttpServletRequest()))
                .isInstanceOfSatisfying(AuthFlowException.class,
                        failure -> assertThat(failure.getMessageCode()).isEqualTo("error.auth.enterprise.ldapLinkRequired"));

        verify(associations).associateLdapWithAuthorityCheck(any(), eq("alice@example.org"), any());
        verify(associations, never()).associateLdapWithJitAuthorityCheck(any(), any(), any());
    }

    @Test
    void nonAllowlistedOrganizationFailsClosedWithoutAssociation() {
        when(organization.getSlug()).thenReturn("other-org");
        when(connections.requireActive(SNAPSHOT.publicHandle()))
                .thenThrow(new DomainNotFoundException("error.auth.enterprise.ldapUnavailable"));

        assertLoginUnavailable("alice", LDAP_PASSWORD);

        verifyNoInteractions(associations, sessions, origins, accounts, memberships, identities, directory);
        verify(throttle).recordFailure(eq("enterprise-ldap"), eq("public-handle:alice"), eq("127.0.0.1"));
    }

    @Test
    void inactiveOrganizationDoesNotUseJitPath() {
        when(organization.getStatus()).thenReturn(OrganizationStatus.SUSPENDED);
        when(associations.associateLdapWithAuthorityCheck(any(), eq("alice@example.org"), any()))
                .thenThrow(new EnterpriseIdentityAssociationException(
                        EnterpriseIdentityAssociationFailure.NO_SAFE_MATCH));

        assertLoginUnavailable("alice", LDAP_PASSWORD);

        verify(associations).associateLdapWithAuthorityCheck(any(), any(), any());
        verify(associations, never()).associateLdapWithJitAuthorityCheck(any(), any(), any());
        verifyNoInteractions(sessions, origins, accounts, memberships, identities);
    }

    @Test
    void associationFailureOtherThanExplicitLinkIsUnavailableAndCreatesNoSession() {
        when(associations.associateLdapWithJitAuthorityCheck(any(), eq("alice@example.org"), any()))
                .thenThrow(new EnterpriseIdentityAssociationException(
                        EnterpriseIdentityAssociationFailure.MEMBERSHIP_UNAVAILABLE));

        assertLoginUnavailable("alice", LDAP_PASSWORD);

        verifyNoInteractions(sessions, origins, accounts, memberships, identities);
        verify(throttle).recordFailure(eq("enterprise-ldap"), eq("public-handle:alice"), eq("127.0.0.1"));
    }

    @Test
    void inactivePlatformAccountAfterAssociationIsRejectedWithoutSession() {
        when(associations.associateLdapWithJitAuthorityCheck(any(), eq("alice@example.org"), any()))
                .thenReturn(new EnterpriseIdentityAssociation("identity", USER, "member-1",
                        IdentityCorrelationStage.JIT_PROVISIONING, true));
        var disabledAccount = new UserAccount(USER, "Alice Example", null, null);
        disabledAccount.setStatus(UserStatus.DISABLED);
        when(accounts.findLockedFreshById(USER)).thenReturn(Optional.of(disabledAccount));

        assertLoginUnavailable("alice", LDAP_PASSWORD);

        verifyNoInteractions(sessions, origins);
    }

    @Test
    void inactiveMembershipAfterAssociationIsRejectedWithoutSession() {
        when(associations.associateLdapWithJitAuthorityCheck(any(), eq("alice@example.org"), any()))
                .thenReturn(new EnterpriseIdentityAssociation("identity", USER, "member-1",
                        IdentityCorrelationStage.JIT_PROVISIONING, true));
        var account = new UserAccount(USER, "Alice Example", null, null);
        when(accounts.findLockedFreshById(USER)).thenReturn(Optional.of(account));
        var member = mock(OrganizationMembership.class);
        when(member.getId()).thenReturn("member-1");
        when(member.getStatus()).thenReturn(OrganizationMembershipStatus.SUSPENDED);
        when(member.getAuthorityVersion()).thenReturn(0L);
        when(memberships.findByOrganizationIdAndId(ORG, "member-1")).thenReturn(Optional.of(member));
        when(memberships.lockActiveAuthorityForRead(ORG, "member-1", USER, 0L)).thenReturn(false);

        assertLoginUnavailable("alice", LDAP_PASSWORD);

        verifyNoInteractions(sessions, origins);
    }

    @Test
    void revokedBindingAfterAssociationIsRejectedWithoutSession() {
        when(associations.associateLdapWithJitAuthorityCheck(any(), eq("alice@example.org"), any()))
                .thenReturn(new EnterpriseIdentityAssociation("identity", USER, "member-1",
                        IdentityCorrelationStage.JIT_PROVISIONING, true));
        var account = new UserAccount(USER, "Alice Example", null, null);
        when(accounts.findLockedFreshById(USER)).thenReturn(Optional.of(account));
        var member = mock(OrganizationMembership.class);
        when(member.getId()).thenReturn("member-1");
        when(member.getStatus()).thenReturn(OrganizationMembershipStatus.ACTIVE);
        when(member.getAuthorityVersion()).thenReturn(0L);
        when(memberships.findByOrganizationIdAndId(ORG, "member-1")).thenReturn(Optional.of(member));
        when(memberships.lockActiveAuthorityForRead(ORG, "member-1", USER, 0L)).thenReturn(true);
        var identity = mock(ExternalIdentity.class);
        when(identity.isActive()).thenReturn(false);
        when(identity.getConnectionId()).thenReturn(CONNECTION);
        when(identity.getUserId()).thenReturn(USER);
        when(identities.findByOrganizationIdAndId(ORG, "identity")).thenReturn(Optional.of(identity));

        assertLoginUnavailable("alice", LDAP_PASSWORD);

        verifyNoInteractions(sessions, origins);
    }

    private void prepareSession(String userId, String membershipId, boolean activeAuthority) {
        var account = new UserAccount(userId, "Alice Example", null, null);
        when(accounts.findLockedFreshById(userId)).thenReturn(Optional.of(account));
        var member = mock(OrganizationMembership.class);
        when(member.getId()).thenReturn(membershipId);
        when(member.getStatus()).thenReturn(OrganizationMembershipStatus.ACTIVE);
        when(member.getAuthorityVersion()).thenReturn(0L);
        when(memberships.findByOrganizationIdAndId(ORG, membershipId)).thenReturn(Optional.of(member));
        when(memberships.lockActiveAuthorityForRead(ORG, membershipId, userId, 0L)).thenReturn(activeAuthority);
        var identity = mock(ExternalIdentity.class);
        when(identity.isActive()).thenReturn(true);
        when(identity.getConnectionId()).thenReturn(CONNECTION);
        when(identity.getUserId()).thenReturn(userId);
        when(identities.findByOrganizationIdAndId(ORG, "identity")).thenReturn(Optional.of(identity));
        when(roles.findByUserId(userId)).thenReturn(List.of());
    }

    private void assertLoginUnavailable(String username, String password) {
        assertThatThrownBy(() -> service.login(SNAPSHOT.publicHandle(), username, password,
                "/skills/acme/shared", "127.0.0.1", new MockHttpServletRequest()))
                .isInstanceOfSatisfying(AuthFlowException.class, failure -> {
                    assertThat(failure.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED);
                    assertThat(failure.getMessageCode()).isEqualTo("error.auth.enterprise.ldapLoginUnavailable");
                });
    }
}
