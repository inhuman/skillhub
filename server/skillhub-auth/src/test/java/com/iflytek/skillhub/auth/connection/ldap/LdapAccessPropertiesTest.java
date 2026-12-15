package com.iflytek.skillhub.auth.connection.ldap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class LdapAccessPropertiesTest {

    @Test
    void defaultsToEntryUuidWithJitProvisioningEnabled() {
        LdapAccessProperties properties = new LdapAccessProperties();

        assertThat(properties.getStableIdentifierAttribute()).isEqualTo("entryUUID");
        assertThat(properties.isJitProvisioningEnabled()).isTrue();
        assertThat(properties.isEnabled()).isFalse();
        assertThat(properties.isSelfLinkEnabled()).isFalse();
    }

    @Test
    void bindsStableIdentifierAttributeAndJitFlagFromConfiguration() {
        Binder binder = new Binder(new MapConfigurationPropertySource(Map.of(
                "skillhub.auth.enterprise.ldap.enabled", "true",
                "skillhub.auth.enterprise.ldap.stable-identifier-attribute", "ipaUniqueID",
                "skillhub.auth.enterprise.ldap.jit-provisioning-enabled", "false")));
        LdapAccessProperties properties = binder.bind("skillhub.auth.enterprise.ldap",
                Bindable.of(LdapAccessProperties.class)).get();

        assertThat(properties.getStableIdentifierAttribute()).isEqualTo("ipaUniqueID");
        assertThat(properties.isJitProvisioningEnabled()).isFalse();
    }

    @Test
    void acceptsAlternateStableDirectoryIdentifierAttributes() {
        LdapAccessProperties properties = new LdapAccessProperties();

        properties.setStableIdentifierAttribute("ipaUniqueID");
        assertThat(properties.getStableIdentifierAttribute()).isEqualTo("ipaUniqueID");
        properties.setStableIdentifierAttribute("entryUUID");
        assertThat(properties.getStableIdentifierAttribute()).isEqualTo("entryUUID");
        properties.setStableIdentifierAttribute("directory-id");
        assertThat(properties.getStableIdentifierAttribute()).isEqualTo("directory-id");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "uid", "UID", "mail", "MAIL", "email", "userPrincipalName", "sAMAccountName", "cn", "displayName",
        "objectGUID", "objectguid"
    })
    void rejectsIdentitySubstituteAttributesRegardlessOfCase(String attribute) {
        LdapAccessProperties properties = new LdapAccessProperties();

        assertThatThrownBy(() -> properties.setStableIdentifierAttribute(attribute))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(properties.getStableIdentifierAttribute()).isEqualTo("entryUUID");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "1entryUUID", "entry UUID", "entryUUID;binary", "uid=*", "entry_uuid",
        "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "entryUUID)(objectClass=*"})
    void rejectsMalformedAttributeNames(String attribute) {
        LdapAccessProperties properties = new LdapAccessProperties();

        assertThatThrownBy(() -> properties.setStableIdentifierAttribute(attribute))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(properties.getStableIdentifierAttribute()).isEqualTo("entryUUID");
    }

    @Test
    void defaultsToNoGroupBaseAndNoRoleGroupMappings() {
        LdapAccessProperties properties = new LdapAccessProperties();

        assertThat(properties.getGroupBaseDn()).isNull();
        assertThat(properties.getRoleGroups()).isEmpty();
        assertThat(properties.getRoleGroupEntries()).isEmpty();
    }

    @Test
    void bindsGroupBaseAndRoleGroupEntriesFromConfiguration() {
        Binder binder = new Binder(new MapConfigurationPropertySource(Map.of(
                "skillhub.auth.enterprise.ldap.group-base-dn", "cn=teams,dc=example,dc=org",
                "skillhub.auth.enterprise.ldap.role-group-entries",
                "cn=reviewers,cn=groups,dc=example,dc=org=REVIEWER_MANAGER;budget-owners=AUDITOR")));
        LdapAccessProperties properties = binder.bind("skillhub.auth.enterprise.ldap",
                Bindable.of(LdapAccessProperties.class)).get();

        assertThat(properties.getGroupBaseDn()).isEqualTo("cn=teams,dc=example,dc=org");
        assertThat(properties.getRoleGroups()).containsExactly(
                new LdapAccessProperties.RoleGroupMapping(
                        "cn=reviewers,cn=groups,dc=example,dc=org", true, "REVIEWER_MANAGER"),
                new LdapAccessProperties.RoleGroupMapping("budget-owners", false, "AUDITOR"));
    }

    @Test
    void blankGroupBaseDnMeansDeriveFromTheUserBase() {
        LdapAccessProperties properties = new LdapAccessProperties();

        properties.setGroupBaseDn("   ");

        assertThat(properties.getGroupBaseDn()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-a-dn", "cn=a,,dc=org", "cn=a,=org", "=bad,dc=org"})
    void rejectsMalformedGroupBaseDn(String groupBase) {
        LdapAccessProperties properties = new LdapAccessProperties();

        assertThatThrownBy(() -> properties.setGroupBaseDn(groupBase))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(properties.getGroupBaseDn()).isNull();
    }

    @Test
    void rejectsGroupMappingsThatGrantSuperAdmin() {
        LdapAccessProperties properties = new LdapAccessProperties();

        assertThatThrownBy(() -> properties.setRoleGroupEntries("reviewers=SUPER_ADMIN"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(properties.getRoleGroups()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"reviewers", "=REVIEWER_MANAGER", "reviewers=", "reviewers=bad role", "bad name=AUDITOR"})
    void rejectsMalformedRoleGroupEntries(String entries) {
        LdapAccessProperties properties = new LdapAccessProperties();

        assertThatThrownBy(() -> properties.setRoleGroupEntries(entries))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(properties.getRoleGroups()).isEmpty();
    }

    @Test
    void emptyRoleGroupEntriesClearTheMappings() {
        LdapAccessProperties properties = new LdapAccessProperties();
        properties.setRoleGroupEntries("reviewers=REVIEWER_MANAGER");

        properties.setRoleGroupEntries("");

        assertThat(properties.getRoleGroups()).isEmpty();
        assertThat(properties.getRoleGroupEntries()).isEmpty();
    }

    @Test
    void normalizesDistinguishedNameGroupKeysAndDeduplicatesEntries() {
        LdapAccessProperties properties = new LdapAccessProperties();

        properties.setRoleGroupEntries(
                "CN=Reviewers,CN=Groups,DC=Example,DC=Org=REVIEWER_MANAGER;"
                + "cn=reviewers,cn=groups,dc=example,dc=org=REVIEWER_MANAGER;Reviewers=AUDITOR");

        assertThat(properties.getRoleGroups()).hasSize(2);
        assertThat(properties.getRoleGroups().get(0).group())
                .isEqualTo("cn=reviewers,cn=groups,dc=example,dc=org");
        assertThat(properties.getRoleGroups().get(1).group()).isEqualTo("Reviewers");
        assertThat(properties.getRoleGroupEntries())
                .isEqualTo("cn=reviewers,cn=groups,dc=example,dc=org=REVIEWER_MANAGER;Reviewers=AUDITOR");
    }

    @Test
    void rejectsNullAttributeName() {
        LdapAccessProperties properties = new LdapAccessProperties();

        assertThatThrownBy(() -> properties.setStableIdentifierAttribute(null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(properties.getStableIdentifierAttribute()).isEqualTo("entryUUID");
    }
}
