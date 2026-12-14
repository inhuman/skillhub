package com.iflytek.skillhub.auth.connection.ldap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
    void rejectsNullAttributeName() {
        LdapAccessProperties properties = new LdapAccessProperties();

        assertThatThrownBy(() -> properties.setStableIdentifierAttribute(null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(properties.getStableIdentifierAttribute()).isEqualTo("entryUUID");
    }
}
