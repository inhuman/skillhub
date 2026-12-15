package com.iflytek.skillhub.auth.connection.ldap;

import static com.iflytek.skillhub.auth.connection.ldap.LdapDirectoryException.Reason.INVALID_CONFIGURATION;

import com.unboundid.ldap.sdk.DN;
import com.unboundid.ldap.sdk.LDAPException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** Deployment-controlled organization and directory endpoint approvals. */
@Component
@ConfigurationProperties("skillhub.auth.enterprise.ldap")
public class LdapAccessProperties {
    private static final String DEFAULT_STABLE_IDENTIFIER_ATTRIBUTE = "entryUUID";
    private static final Pattern STABLE_IDENTIFIER_ATTRIBUTE = Pattern.compile("[A-Za-z][A-Za-z0-9-]{0,63}");
    private static final Pattern ROLE_CODE = Pattern.compile("[A-Z][A-Z0-9_]{0,63}");
    private static final Pattern GROUP_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._@-]{0,127}");
    /** A directory group can never grant the platform super administrator role. */
    private static final String FORBIDDEN_GROUP_ROLE = "SUPER_ADMIN";
    private static final int MAX_DN_LENGTH = 4096;
    /** Login names and profile fields are never stable directory identifiers. */
    private static final Set<String> UNSTABLE_IDENTIFIER_ATTRIBUTES = Set.of(
            "uid", "mail", "email", "userprincipalname", "samaccountname", "cn", "displayname", "objectguid");

    private boolean enabled;
    private boolean selfLinkEnabled;
    private boolean jitProvisioningEnabled = true;
    private String stableIdentifierAttribute = DEFAULT_STABLE_IDENTIFIER_ATTRIBUTE;
    private Set<String> allowedOrganizations = Set.of();
    private Map<String, Set<String>> approvedEndpoints = Map.of();
    private String groupBaseDn;
    private String roleGroupEntries = "";
    private List<RoleGroupMapping> roleGroups = List.of();

    /** One configured directory-group to platform-role mapping. */
    public record RoleGroupMapping(String group, boolean distinguishedName, String roleCode) {
        public RoleGroupMapping {
            if (group == null || roleCode == null) {
                throw new IllegalArgumentException("LDAP role group mapping requires a group and a role");
            }
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isSelfLinkEnabled() {
        return selfLinkEnabled;
    }

    public void setSelfLinkEnabled(boolean selfLinkEnabled) {
        this.selfLinkEnabled = selfLinkEnabled;
    }

    public boolean isJitProvisioningEnabled() {
        return jitProvisioningEnabled;
    }

    public void setJitProvisioningEnabled(boolean jitProvisioningEnabled) {
        this.jitProvisioningEnabled = jitProvisioningEnabled;
    }

    public String getStableIdentifierAttribute() {
        return stableIdentifierAttribute;
    }

    public void setStableIdentifierAttribute(String stableIdentifierAttribute) {
        if (stableIdentifierAttribute == null
                || !STABLE_IDENTIFIER_ATTRIBUTE.matcher(stableIdentifierAttribute).matches()
                || UNSTABLE_IDENTIFIER_ATTRIBUTES.contains(stableIdentifierAttribute.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("Unsupported LDAP stable identifier attribute");
        }
        this.stableIdentifierAttribute = stableIdentifierAttribute;
    }

    public Set<String> getAllowedOrganizations() {
        return allowedOrganizations;
    }

    public void setAllowedOrganizations(Set<String> allowedOrganizations) {
        this.allowedOrganizations = Set.copyOf(allowedOrganizations);
    }

    public Map<String, Set<String>> getApprovedEndpoints() {
        return approvedEndpoints;
    }

    public void setApprovedEndpoints(Map<String, Set<String>> approvedEndpoints) {
        Map<String, Set<String>> normalized = new HashMap<>();
        approvedEndpoints.forEach((authority, endpoints) -> normalized.put(
                LdapConnectionConfiguration.validateAuthority(authority),
                endpoints.stream()
                        .map(LdapConnectionConfiguration::normalizeEndpoint)
                        .collect(Collectors.toUnmodifiableSet())));
        this.approvedEndpoints = Map.copyOf(normalized);
    }

    public String getGroupBaseDn() {
        return groupBaseDn;
    }

    public void setGroupBaseDn(String groupBaseDn) {
        if (groupBaseDn == null || groupBaseDn.isBlank()) {
            this.groupBaseDn = null;
            return;
        }
        this.groupBaseDn = parseDn(groupBaseDn, "Unsupported LDAP group base DN");
    }

    public String getRoleGroupEntries() {
        return roleGroupEntries;
    }

    /**
     * Parses semicolon-separated {@code <group|DN>=<ROLE>} entries. Semicolons keep DN values
     * usable because distinguished names contain commas.
     */
    public void setRoleGroupEntries(String entries) {
        if (entries == null || entries.isBlank()) {
            this.roleGroupEntries = "";
            this.roleGroups = List.of();
            return;
        }
        List<RoleGroupMapping> parsed = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String rawEntry : entries.split(";")) {
            String entry = rawEntry.strip();
            if (entry.isEmpty()) {
                continue;
            }
            int separator = entry.lastIndexOf('=');
            if (separator <= 0 || separator == entry.length() - 1) {
                throw new IllegalArgumentException("Unsupported LDAP role group entry");
            }
            String group = entry.substring(0, separator).strip();
            String roleCode = entry.substring(separator + 1).strip();
            if (!ROLE_CODE.matcher(roleCode).matches() || FORBIDDEN_GROUP_ROLE.equals(roleCode)) {
                throw new IllegalArgumentException("Unsupported LDAP role group role");
            }
            RoleGroupMapping mapping = groupMapping(group, roleCode);
            String key = (mapping.distinguishedName() ? mapping.group() : mapping.group().toLowerCase(Locale.ROOT))
                    + "=" + roleCode;
            if (seen.add(key)) {
                parsed.add(mapping);
            }
        }
        this.roleGroups = List.copyOf(parsed);
        this.roleGroupEntries = this.roleGroups.stream()
                .map(mapping -> mapping.group() + "=" + mapping.roleCode())
                .collect(Collectors.joining(";"));
    }

    public List<RoleGroupMapping> getRoleGroups() {
        return roleGroups;
    }

    private static RoleGroupMapping groupMapping(String group, String roleCode) {
        if (group.indexOf('=') >= 0) {
            return new RoleGroupMapping(parseDn(group, "Unsupported LDAP role group DN"), true, roleCode);
        }
        if (!GROUP_NAME.matcher(group).matches()) {
            throw new IllegalArgumentException("Unsupported LDAP role group name");
        }
        return new RoleGroupMapping(group, false, roleCode);
    }

    private static String parseDn(String value, String message) {
        String stripped = value.strip();
        if (stripped.length() > MAX_DN_LENGTH || stripped.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(message);
        }
        try {
            DN dn = new DN(stripped);
            if (!dn.isNullDN()) {
                return dn.toNormalizedString();
            }
        } catch (LDAPException malformed) {
            throw new IllegalArgumentException(message);
        }
        throw new IllegalArgumentException(message);
    }

    public boolean allowsOrganization(String slug) {
        return enabled && slug != null && allowedOrganizations.contains(slug);
    }

    public void validateApproval(LdapConnectionConfiguration configuration) {
        if (!enabled || !approvedEndpoints.getOrDefault(configuration.authority(), Set.of())
                .contains(configuration.url())) {
            throw new LdapDirectoryException(INVALID_CONFIGURATION);
        }
    }
}
