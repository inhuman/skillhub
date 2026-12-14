package com.iflytek.skillhub.auth.connection.ldap;

import static com.iflytek.skillhub.auth.connection.ldap.LdapDirectoryException.Reason.INVALID_CONFIGURATION;

import java.util.HashMap;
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
    /** Login names and profile fields are never stable directory identifiers. */
    private static final Set<String> UNSTABLE_IDENTIFIER_ATTRIBUTES = Set.of(
            "uid", "mail", "email", "userprincipalname", "samaccountname", "cn", "displayname", "objectguid");

    private boolean enabled;
    private boolean selfLinkEnabled;
    private boolean jitProvisioningEnabled = true;
    private String stableIdentifierAttribute = DEFAULT_STABLE_IDENTIFIER_ATTRIBUTE;
    private Set<String> allowedOrganizations = Set.of();
    private Map<String, Set<String>> approvedEndpoints = Map.of();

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
