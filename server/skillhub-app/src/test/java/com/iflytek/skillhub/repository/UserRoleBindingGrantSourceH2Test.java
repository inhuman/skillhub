package com.iflytek.skillhub.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.iflytek.skillhub.auth.entity.Role;
import com.iflytek.skillhub.auth.entity.UserRoleBinding;
import com.iflytek.skillhub.auth.repository.RoleRepository;
import com.iflytek.skillhub.auth.repository.UserRoleBindingRepository;
import jakarta.persistence.EntityManager;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;

/** The grant source column and manual-only cleanup must behave on a real relational schema. */
@DataJpaTest
@ActiveProfiles("test")
class UserRoleBindingGrantSourceH2Test {
    @Autowired RoleRepository roles;
    @Autowired UserRoleBindingRepository bindings;
    @Autowired EntityManager em;

    @Test
    void grantSourceDefaultsToManualAndPersistsLdapSource() {
        String userId = "h2-" + UUID.randomUUID();
        Role manualRole = role("REVIEWER_MANAGER");
        Role ldapRole = role("AUDITOR");
        bindings.save(new UserRoleBinding(userId, manualRole));
        bindings.save(new UserRoleBinding(userId, ldapRole, UserRoleBinding.SOURCE_LDAP));
        em.flush();
        em.clear();

        assertThat(bindings.findByUserId(userId))
                .extracting(binding -> binding.getRole().getCode(), UserRoleBinding::getGrantSource)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple(manualRole.getCode(), UserRoleBinding.SOURCE_MANUAL),
                        org.assertj.core.groups.Tuple.tuple(ldapRole.getCode(), UserRoleBinding.SOURCE_LDAP));
    }

    @Test
    void deleteByRoleAndGrantSourceRemovesOnlyTheLdapRow() {
        String userId = "h2-" + UUID.randomUUID();
        Role manualRole = role("REVIEWER_MANAGER");
        Role ldapRole = role("AUDITOR");
        bindings.save(new UserRoleBinding(userId, manualRole, UserRoleBinding.SOURCE_MANUAL));
        bindings.save(new UserRoleBinding(userId, ldapRole, UserRoleBinding.SOURCE_LDAP));
        em.flush();
        em.clear();

        long removedManual = bindings.deleteByUserIdAndRole_CodeAndGrantSource(userId,
                manualRole.getCode(), UserRoleBinding.SOURCE_LDAP);
        long removedLdap = bindings.deleteByUserIdAndRole_CodeAndGrantSource(userId,
                ldapRole.getCode(), UserRoleBinding.SOURCE_LDAP);
        em.flush();
        em.clear();

        assertThat(removedManual).isZero();
        assertThat(removedLdap).isEqualTo(1);
        assertThat(bindings.findByUserId(userId)).singleElement().satisfies(binding -> {
            assertThat(binding.getRole().getCode()).isEqualTo(manualRole.getCode());
            assertThat(binding.getGrantSource()).isEqualTo(UserRoleBinding.SOURCE_MANUAL);
        });

        long removedAllManual = bindings.deleteByUserIdAndGrantSource(userId, UserRoleBinding.SOURCE_MANUAL);
        em.flush();
        em.clear();

        assertThat(removedAllManual).isEqualTo(1);
        assertThat(bindings.findByUserId(userId)).isEmpty();
    }

    @Test
    void manualAndLdapRowsForTheSameRoleCannotCoexist() {
        String userId = "h2-" + UUID.randomUUID();
        Role role = role("REVIEWER_MANAGER");
        bindings.save(new UserRoleBinding(userId, role, UserRoleBinding.SOURCE_MANUAL));

        assertThatThrownBy(() -> bindings.save(new UserRoleBinding(userId, role, UserRoleBinding.SOURCE_LDAP)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void unsupportedGrantSourceIsRejectedBeforePersistence() {
        assertThatThrownBy(() -> new UserRoleBinding("h2-" + UUID.randomUUID(), role("AUDITOR"), "group"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private Role role(String code) {
        Role role = new Role();
        ReflectionTestUtils.setField(role, "code", code + "_" + UUID.randomUUID().toString().substring(0, 8));
        ReflectionTestUtils.setField(role, "name", code);
        return roles.save(role);
    }
}
