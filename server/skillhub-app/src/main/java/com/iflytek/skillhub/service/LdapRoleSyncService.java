package com.iflytek.skillhub.service;

import com.iflytek.skillhub.auth.connection.ldap.LdapAccessProperties;
import com.iflytek.skillhub.auth.connection.ldap.LdapAccessProperties.RoleGroupMapping;
import com.iflytek.skillhub.auth.connection.ldap.LdapConnectionConfiguration;
import com.iflytek.skillhub.auth.connection.ldap.LdapDirectoryClient;
import com.iflytek.skillhub.auth.entity.UserRoleBinding;
import com.iflytek.skillhub.auth.repository.RoleRepository;
import com.iflytek.skillhub.auth.repository.UserRoleBindingRepository;
import com.unboundid.ldap.sdk.DN;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.RDN;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Synchronizes configured LDAP group membership into persistent role bindings owned by the
 * directory ({@code grant_source='ldap'}). Manual bindings are never removed or duplicated:
 * when a role is both manually granted and mapped from a group, the manual row wins.
 * A group read failure fails closed for the mapped roles only; the sign-in itself continues.
 */
@Service
public class LdapRoleSyncService {
    private static final Logger log = LoggerFactory.getLogger(LdapRoleSyncService.class);
    /** A directory group can never grant the platform super administrator role. */
    private static final String FORBIDDEN_GROUP_ROLE = "SUPER_ADMIN";

    private final LdapAccessProperties accessProperties;
    private final LdapDirectoryClient directory;
    private final UserRoleBindingRepository roleBindings;
    private final RoleRepository roles;

    public LdapRoleSyncService(LdapAccessProperties accessProperties, LdapDirectoryClient directory,
                               UserRoleBindingRepository roleBindings, RoleRepository roles) {
        this.accessProperties = accessProperties;
        this.directory = directory;
        this.roleBindings = roleBindings;
        this.roles = roles;
    }

    public void sync(String userId, LdapConnectionConfiguration configuration,
                     Supplier<String> servicePassword, String loginName) {
        List<RoleGroupMapping> mappings = accessProperties.getRoleGroups();
        if (mappings.isEmpty()) {
            return;
        }
        Map<String, List<RoleGroupMapping>> byRole = new LinkedHashMap<>();
        for (RoleGroupMapping mapping : mappings) {
            if (FORBIDDEN_GROUP_ROLE.equals(mapping.roleCode())) {
                continue;
            }
            byRole.computeIfAbsent(mapping.roleCode(), key -> new ArrayList<>()).add(mapping);
        }
        if (configuration == null) {
            // Legacy connections carry no directory configuration, so membership cannot be verified.
            reconcile(userId, byRole, Set.of());
            return;
        }
        Set<String> matchedGroups;
        try {
            matchedGroups = directory.groups(configuration, servicePassword.get(), loginName).stream()
                    .map(LdapRoleSyncService::normalizeDn)
                    .flatMap(Optional::stream)
                    .collect(Collectors.toSet());
        } catch (RuntimeException failure) {
            log.debug("LDAP group read failed; mapped roles are not granted at this sign-in");
            reconcile(userId, byRole, Set.of());
            return;
        }
        reconcile(userId, byRole, grantedRoles(byRole, matchedGroups));
    }

    private Set<String> grantedRoles(Map<String, List<RoleGroupMapping>> byRole, Set<String> matchedGroups) {
        Set<String> granted = new LinkedHashSet<>();
        byRole.forEach((roleCode, mappings) -> {
            for (RoleGroupMapping mapping : mappings) {
                if (matches(mapping, matchedGroups)) {
                    granted.add(roleCode);
                    return;
                }
            }
        });
        return granted;
    }

    private static boolean matches(RoleGroupMapping mapping, Set<String> matchedGroups) {
        if (mapping.distinguishedName()) {
            return matchedGroups.contains(normalizeDn(mapping.group()).orElse(mapping.group()));
        }
        return matchedGroups.stream().anyMatch(dn -> commonName(dn)
                .map(value -> value.equalsIgnoreCase(mapping.group())).orElse(false));
    }

    private void reconcile(String userId, Map<String, List<RoleGroupMapping>> byRole, Set<String> granted) {
        List<UserRoleBinding> existing = roleBindings.findByUserId(userId);
        for (String roleCode : byRole.keySet()) {
            if (!granted.contains(roleCode)) {
                // Unverified membership holds no role: only the ldap-managed row of this role is removed.
                roleBindings.deleteByUserIdAndRole_CodeAndGrantSource(userId, roleCode,
                        UserRoleBinding.SOURCE_LDAP);
                continue;
            }
            boolean alreadyBound = existing.stream()
                    .anyMatch(binding -> roleCode.equals(binding.getRole().getCode()));
            if (alreadyBound) {
                // Either a manual row (which wins and survives group exit) or the ldap row itself.
                continue;
            }
            roles.findByCode(roleCode).ifPresentOrElse(
                    role -> roleBindings.save(new UserRoleBinding(userId, role, UserRoleBinding.SOURCE_LDAP)),
                    () -> log.debug("LDAP group role mapping targets an unknown role; skipped"));
        }
    }

    private static Optional<String> normalizeDn(String value) {
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        try {
            DN dn = new DN(value);
            return dn.isNullDN() ? Optional.empty() : Optional.of(dn.toNormalizedString());
        } catch (LDAPException malformed) {
            return Optional.empty();
        }
    }

    private static Optional<String> commonName(String normalizedDn) {
        try {
            RDN rdn = new DN(normalizedDn).getRDN();
            String[] names = rdn.getAttributeNames();
            String[] values = rdn.getAttributeValues();
            if (names.length != 1 || values.length != 1 || !"cn".equalsIgnoreCase(names[0])) {
                return Optional.empty();
            }
            return Optional.of(values[0]);
        } catch (LDAPException malformed) {
            return Optional.empty();
        }
    }
}
