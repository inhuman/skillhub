package com.iflytek.skillhub.service;

import static com.iflytek.skillhub.auth.connection.ldap.LdapDirectoryException.Reason.UNAVAILABLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.iflytek.skillhub.auth.connection.ldap.LdapAccessProperties;
import com.iflytek.skillhub.auth.connection.ldap.LdapConnectionConfiguration;
import com.iflytek.skillhub.auth.connection.ldap.LdapDirectoryClient;
import com.iflytek.skillhub.auth.connection.ldap.LdapDirectoryException;
import com.iflytek.skillhub.auth.connection.ldap.LdapDirectoryType;
import com.iflytek.skillhub.auth.entity.Role;
import com.iflytek.skillhub.auth.entity.UserRoleBinding;
import com.iflytek.skillhub.auth.repository.RoleRepository;
import com.iflytek.skillhub.auth.repository.UserRoleBindingRepository;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
class LdapRoleSyncServiceTest {
    private static final String USER = "user-1";
    private static final String LOGIN = "alice";
    private static final String SERVICE_PASSWORD = "service-password-proof";
    private static final String REVIEWERS_DN = "cn=reviewers,cn=groups,cn=accounts,dc=example,dc=org";
    private static final LdapConnectionConfiguration CONFIGURATION = new LdapConnectionConfiguration(
            "directory", "ldaps://directory.example", LdapDirectoryType.OPENLDAP,
            "cn=users,cn=accounts,dc=example,dc=org", null, "cn=reader,cn=accounts,dc=example,dc=org");

    @Mock
    private LdapDirectoryClient directory;
    @Mock
    private UserRoleBindingRepository roleBindings;
    @Mock
    private RoleRepository roles;

    private LdapAccessProperties access;
    private LdapRoleSyncService service;

    @BeforeEach
    void setUp() {
        access = new LdapAccessProperties();
        access.setEnabled(true);
        service = new LdapRoleSyncService(access, directory, roleBindings, roles);
    }

    @Test
    void configuredGroupGrantsLdapManagedRoleAtSignIn() {
        access.setRoleGroupEntries(REVIEWERS_DN + "=REVIEWER_MANAGER;budget-owners=AUDITOR");
        when(directory.groups(CONFIGURATION, SERVICE_PASSWORD, LOGIN)).thenReturn(java.util.Set.of(REVIEWERS_DN));
        when(roleBindings.findByUserId(USER)).thenReturn(List.of());
        when(roles.findByCode("REVIEWER_MANAGER")).thenReturn(Optional.of(role("REVIEWER_MANAGER")));

        service.sync(USER, CONFIGURATION, () -> SERVICE_PASSWORD, LOGIN);

        var saved = ArgumentCaptor.forClass(UserRoleBinding.class);
        verify(roleBindings).save(saved.capture());
        assertThat(saved.getValue().getUserId()).isEqualTo(USER);
        assertThat(saved.getValue().getRole().getCode()).isEqualTo("REVIEWER_MANAGER");
        assertThat(saved.getValue().getGrantSource()).isEqualTo(UserRoleBinding.SOURCE_LDAP);
        verify(roleBindings).deleteByUserIdAndRole_CodeAndGrantSource(USER, "AUDITOR", UserRoleBinding.SOURCE_LDAP);
        verify(roleBindings, never()).deleteByUserIdAndRole_CodeAndGrantSource(USER, "REVIEWER_MANAGER",
                UserRoleBinding.SOURCE_LDAP);
    }

    @Test
    void existingLdapManagedBindingIsKeptOnRepeatSignIn() {
        access.setRoleGroupEntries(REVIEWERS_DN + "=REVIEWER_MANAGER");
        when(directory.groups(CONFIGURATION, SERVICE_PASSWORD, LOGIN)).thenReturn(java.util.Set.of(REVIEWERS_DN));
        when(roleBindings.findByUserId(USER)).thenReturn(List.of(
                new UserRoleBinding(USER, role("REVIEWER_MANAGER"), UserRoleBinding.SOURCE_LDAP)));

        service.sync(USER, CONFIGURATION, () -> SERVICE_PASSWORD, LOGIN);

        verify(roleBindings, never()).save(any(UserRoleBinding.class));
        verify(roleBindings, never()).deleteByUserIdAndRole_CodeAndGrantSource(anyString(), anyString(), anyString());
    }

    @Test
    void roleMappedToSeveralGroupsIsGrantedWhenAnyGroupMatches() {
        access.setRoleGroupEntries("reviewers=REVIEWER_MANAGER;operators=REVIEWER_MANAGER");
        when(directory.groups(CONFIGURATION, SERVICE_PASSWORD, LOGIN)).thenReturn(java.util.Set.of(
                "cn=operators,cn=groups,cn=accounts,dc=example,dc=org"));
        when(roleBindings.findByUserId(USER)).thenReturn(List.of());
        when(roles.findByCode("REVIEWER_MANAGER")).thenReturn(Optional.of(role("REVIEWER_MANAGER")));

        service.sync(USER, CONFIGURATION, () -> SERVICE_PASSWORD, LOGIN);

        verify(roleBindings).save(any(UserRoleBinding.class));
    }

    @Test
    void groupAbsenceRemovesOnlyLdapManagedBindingOfMappedRole() {
        access.setRoleGroupEntries(REVIEWERS_DN + "=REVIEWER_MANAGER");
        when(directory.groups(CONFIGURATION, SERVICE_PASSWORD, LOGIN)).thenReturn(java.util.Set.of());

        service.sync(USER, CONFIGURATION, () -> SERVICE_PASSWORD, LOGIN);

        verify(roleBindings).deleteByUserIdAndRole_CodeAndGrantSource(USER, "REVIEWER_MANAGER",
                UserRoleBinding.SOURCE_LDAP);
        verify(roleBindings, never()).deleteByUserId(anyString());
        verify(roleBindings, never()).deleteByUserIdAndGrantSource(anyString(), anyString());
        verify(roleBindings, never()).save(any(UserRoleBinding.class));
    }

    @Test
    void manualBindingIsPreservedWhenTheGroupDisappears() {
        access.setRoleGroupEntries(REVIEWERS_DN + "=REVIEWER_MANAGER");
        when(directory.groups(CONFIGURATION, SERVICE_PASSWORD, LOGIN)).thenReturn(java.util.Set.of());
        when(roleBindings.findByUserId(USER)).thenReturn(List.of(
                new UserRoleBinding(USER, role("REVIEWER_MANAGER"), UserRoleBinding.SOURCE_MANUAL)));

        service.sync(USER, CONFIGURATION, () -> SERVICE_PASSWORD, LOGIN);

        verify(roleBindings).deleteByUserIdAndRole_CodeAndGrantSource(USER, "REVIEWER_MANAGER",
                UserRoleBinding.SOURCE_LDAP);
        verify(roleBindings, never()).delete(any(UserRoleBinding.class));
    }

    @Test
    void manualAndLdapCoincidenceKeepsTheManualRowWithoutDuplicating() {
        access.setRoleGroupEntries(REVIEWERS_DN + "=REVIEWER_MANAGER");
        when(directory.groups(CONFIGURATION, SERVICE_PASSWORD, LOGIN)).thenReturn(java.util.Set.of(REVIEWERS_DN));
        var manual = new UserRoleBinding(USER, role("REVIEWER_MANAGER"), UserRoleBinding.SOURCE_MANUAL);
        when(roleBindings.findByUserId(USER)).thenReturn(List.of(manual));

        service.sync(USER, CONFIGURATION, () -> SERVICE_PASSWORD, LOGIN);

        verify(roleBindings, never()).save(any(UserRoleBinding.class));
        verify(roleBindings, never()).deleteByUserIdAndRole_CodeAndGrantSource(anyString(), anyString(), anyString());
        assertThat(manual.getGrantSource()).isEqualTo(UserRoleBinding.SOURCE_MANUAL);
    }

    @Test
    void groupReadFailureFailsClosedForMappedRolesWithoutFailingSignIn() {
        access.setRoleGroupEntries(REVIEWERS_DN + "=REVIEWER_MANAGER");
        when(directory.groups(CONFIGURATION, SERVICE_PASSWORD, LOGIN))
                .thenThrow(new LdapDirectoryException(UNAVAILABLE));

        service.sync(USER, CONFIGURATION, () -> SERVICE_PASSWORD, LOGIN);

        verify(roleBindings).deleteByUserIdAndRole_CodeAndGrantSource(USER, "REVIEWER_MANAGER",
                UserRoleBinding.SOURCE_LDAP);
        verify(roleBindings, never()).save(any(UserRoleBinding.class));
    }

    @Test
    void groupNameMappingMatchesCommonNameCaseInsensitivelyAndIgnoresUnmappedGroups() {
        access.setRoleGroupEntries("Reviewers=REVIEWER_MANAGER");
        when(directory.groups(CONFIGURATION, SERVICE_PASSWORD, LOGIN)).thenReturn(java.util.Set.of(
                "CN=Reviewers,CN=Groups,CN=Accounts,DC=Example,DC=Org",
                "cn=unrelated,cn=groups,cn=accounts,dc=example,dc=org"));
        when(roleBindings.findByUserId(USER)).thenReturn(List.of());
        when(roles.findByCode("REVIEWER_MANAGER")).thenReturn(Optional.of(role("REVIEWER_MANAGER")));

        service.sync(USER, CONFIGURATION, () -> SERVICE_PASSWORD, LOGIN);

        verify(roleBindings).save(any(UserRoleBinding.class));
    }

    @Test
    void distinguishedNameMappingRequiresTheWholeGroupDn() {
        access.setRoleGroupEntries(REVIEWERS_DN + "=REVIEWER_MANAGER");
        when(directory.groups(CONFIGURATION, SERVICE_PASSWORD, LOGIN)).thenReturn(java.util.Set.of(
                "cn=reviewers,cn=groups,cn=accounts,dc=other,dc=org"));

        service.sync(USER, CONFIGURATION, () -> SERVICE_PASSWORD, LOGIN);

        verify(roleBindings).deleteByUserIdAndRole_CodeAndGrantSource(USER, "REVIEWER_MANAGER",
                UserRoleBinding.SOURCE_LDAP);
        verify(roleBindings, never()).save(any(UserRoleBinding.class));
    }

    @Test
    void ldapGroupNeverGrantsSuperAdmin() {
        assertThatThrownBy(() -> access.setRoleGroupEntries("reviewers=SUPER_ADMIN"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(access.getRoleGroups()).isEmpty();
    }

    @Test
    void rolesWithoutAConfiguredGroupAreNeverTouched() {
        access.setRoleGroupEntries(REVIEWERS_DN + "=REVIEWER_MANAGER");
        when(directory.groups(CONFIGURATION, SERVICE_PASSWORD, LOGIN)).thenReturn(java.util.Set.of(REVIEWERS_DN));
        when(roleBindings.findByUserId(USER)).thenReturn(List.of(
                new UserRoleBinding(USER, role("AUDITOR"), UserRoleBinding.SOURCE_LDAP),
                new UserRoleBinding(USER, role("SUPER_ADMIN"), UserRoleBinding.SOURCE_MANUAL)));
        when(roles.findByCode("REVIEWER_MANAGER")).thenReturn(Optional.of(role("REVIEWER_MANAGER")));

        service.sync(USER, CONFIGURATION, () -> SERVICE_PASSWORD, LOGIN);

        verify(roleBindings).save(any(UserRoleBinding.class));
        verify(roleBindings, never()).deleteByUserIdAndRole_CodeAndGrantSource(USER, "AUDITOR",
                UserRoleBinding.SOURCE_LDAP);
        verify(roleBindings, never()).deleteByUserIdAndRole_CodeAndGrantSource(USER, "SUPER_ADMIN",
                UserRoleBinding.SOURCE_LDAP);
        verify(roleBindings, never()).deleteByUserIdAndGrantSource(anyString(), anyString());
    }

    @Test
    void withoutConfiguredMappingsTheDirectoryIsNotRead() {
        service.sync(USER, CONFIGURATION, () -> SERVICE_PASSWORD, LOGIN);

        verifyNoInteractions(directory, roleBindings, roles);
    }

    @Test
    void legacyConnectionWithoutDirectoryConfigurationFailsClosedForMappedRoles() {
        access.setRoleGroupEntries(REVIEWERS_DN + "=REVIEWER_MANAGER");

        service.sync(USER, null, () -> SERVICE_PASSWORD, LOGIN);

        verify(roleBindings).deleteByUserIdAndRole_CodeAndGrantSource(USER, "REVIEWER_MANAGER",
                UserRoleBinding.SOURCE_LDAP);
        verify(roleBindings, never()).save(any(UserRoleBinding.class));
        verifyNoInteractions(directory, roles);
    }

    @Test
    void unknownConfiguredRoleIsSkippedWithoutCreatingABinding() {
        access.setRoleGroupEntries(REVIEWERS_DN + "=REVIEWER_MANAGER");
        when(directory.groups(CONFIGURATION, SERVICE_PASSWORD, LOGIN)).thenReturn(java.util.Set.of(REVIEWERS_DN));
        when(roleBindings.findByUserId(USER)).thenReturn(List.of());
        when(roles.findByCode("REVIEWER_MANAGER")).thenReturn(Optional.empty());

        service.sync(USER, CONFIGURATION, () -> SERVICE_PASSWORD, LOGIN);

        verify(roleBindings, never()).save(any(UserRoleBinding.class));
    }

    private static Role role(String code) {
        Role role = new Role();
        ReflectionTestUtils.setField(role, "code", code);
        ReflectionTestUtils.setField(role, "name", code);
        return role;
    }
}
