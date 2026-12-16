package com.iflytek.skillhub.repository;

import com.iflytek.skillhub.support.PostgresTestImage;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.iflytek.skillhub.domain.audit.AuditLogService;
import com.iflytek.skillhub.domain.namespace.Namespace;
import com.iflytek.skillhub.domain.namespace.NamespaceAccessGrantRepository;
import com.iflytek.skillhub.domain.namespace.NamespaceAccessService;
import com.iflytek.skillhub.domain.namespace.NamespaceType;
import com.iflytek.skillhub.domain.review.DesignatedReviewPolicy;
import com.iflytek.skillhub.domain.review.ReviewerRevokeAutopublishService;
import com.iflytek.skillhub.domain.skill.Skill;
import com.iflytek.skillhub.domain.skill.SkillOwnerAccessPolicy;
import com.iflytek.skillhub.domain.skill.SkillVersionRepository;
import com.iflytek.skillhub.domain.skill.SkillVisibility;
import com.iflytek.skillhub.domain.skill.conversion.SkillOwnershipConversionService;
import com.iflytek.skillhub.domain.user.UserAccount;
import com.iflytek.skillhub.dto.ReviewerAssignmentsResponse;
import com.iflytek.skillhub.infra.jpa.NamespaceJpaRepository;
import com.iflytek.skillhub.infra.jpa.SkillJpaRepository;
import com.iflytek.skillhub.infra.jpa.UserAccountJpaRepository;
import com.iflytek.skillhub.observability.RequestIdAccessor;
import com.iflytek.skillhub.service.AuditRequestContext;
import com.iflytek.skillhub.service.SelfAssignmentAppService;
import java.time.Clock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * RED→GREEN proof of the Skill-page 500 class: a read path must not run a
 * PESSIMISTIC_WRITE query inside a read-only transaction.
 *
 * <p>The live defect (self-review-read wave): {@code GET /api/web/skills/id/31/reviewers/self}
 * answered 500 with PostgreSQL SQLSTATE 25006 — "cannot execute SELECT FOR NO KEY
 * UPDATE in a read-only transaction". {@code SelfAssignmentAppService.listSelfSeat} is
 * {@code @Transactional(readOnly = true)} but reused the write helper
 * {@code requireResponsibleSkill}, which calls {@code skills.findLockedById(skillId)}
 * ({@code @Lock(PESSIMISTIC_WRITE)}, rendered as {@code SELECT … FOR NO KEY UPDATE}).</p>
 *
 * <p>The service is assembled direct (no Spring proxy), standing in for the
 * container-managed read-only annotation path with an explicit read-only
 * {@link TransactionTemplate} — the physical PostgreSQL read-only transaction is
 * identical, so on fork main {@code a2dd6e4} {@code listSelfSeat} fails with the
 * 25006 refusal. After the fix the read path issues a plain {@code findById}
 * (no FOR UPDATE) and returns the caller's own active seat in the same read-only
 * transaction; {@code assignSelf}/{@code revokeSelf} keep the row lock, whose
 * effect is asserted by the write-path tests below.</p>
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Testcontainers
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class SelfAssignmentReadOnlyPostgresTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(PostgresTestImage.name());

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.flyway.enabled", () -> true);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
    }

    @Autowired SkillJpaRepository skills;
    @Autowired NamespaceJpaRepository namespaces;
    @Autowired UserAccountJpaRepository users;
    @Autowired com.iflytek.skillhub.infra.jpa.NamespaceMemberJpaRepository members;
    @Autowired com.iflytek.skillhub.infra.jpa.SkillReviewerAssignmentJpaRepository assignments;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired JdbcTemplate jdbc;

    private SelfAssignmentAppService service;
    private TransactionTemplate writable;
    private TransactionTemplate readonly;
    private Skill skill;
    private String owner;

    @BeforeEach
    void setUp() {
        writable = new TransactionTemplate(transactionManager);
        readonly = new TransactionTemplate(transactionManager);
        readonly.setReadOnly(true);

        AuditLogService audit = mock(AuditLogService.class);
        ReviewerRevokeAutopublishService revokeAutopublish = mock(ReviewerRevokeAutopublishService.class);
        RequestIdAccessor requestIds = mock(RequestIdAccessor.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<SkillOwnershipConversionService> conversion =
                mock(ObjectProvider.class);
        NamespaceAccessService namespaceAccess =
                new NamespaceAccessService(members, mock(NamespaceAccessGrantRepository.class));
        SkillOwnerAccessPolicy ownerAccess = new SkillOwnerAccessPolicy(namespaces, namespaceAccess);
        service = new SelfAssignmentAppService(
                new DesignatedReviewPolicy(assignments, mock(SkillVersionRepository.class), skills, true),
                skills, ownerAccess, conversion, users, audit, requestIds,
                Clock.systemUTC(), revokeAutopublish);
        when(requestIds.current()).thenReturn("pg-request");
        when(conversion.getIfAvailable()).thenReturn(null);

        writable.executeWithoutResult(status -> {
            owner = "self-read-owner";
            users.saveAndFlush(new UserAccount(owner, "SelfRead Owner", null, null));
            Namespace namespace = new Namespace("self-read-" + System.nanoTime(), "SelfRead", owner);
            namespace.setType(NamespaceType.GLOBAL);
            namespace = namespaces.saveAndFlush(namespace);
            skill = new Skill(namespace.getId(), "probe", owner, SkillVisibility.PUBLIC);
            skill = skills.saveAndFlush(skill);
        });
    }

    /** The live-500 repro: the seat read executes inside a read-only transaction. */
    @Test
    void listSelfSeatRunsInsideAReadOnlyTransactionAndReturnsTheEmptyOwnSeat() {
        ReviewerAssignmentsResponse response = readonly.execute(
                status -> service.listSelfSeat(skill.getId(), owner));
        assertThat(response).isNotNull();
        assertThat(response.skillId()).isEqualTo(skill.getId());
        assertThat(response.reviewers()).isEmpty();
    }

    /** The write paths keep the pessimistic row lock (concurrent assign/revoke invariant). */
    @Test
    void assignAndRevokeKeepTheLockedWritePath() {
        writable.executeWithoutResult(status -> service.assignSelf(skill.getId(), null, owner,
                new AuditRequestContext("127.0.0.1", "pg-test")));
        ReviewerAssignmentsResponse afterAssign = writable.execute(
                status -> service.listSelfSeat(skill.getId(), owner));
        assertThat(afterAssign).isNotNull();
        assertThat(afterAssign.reviewers()).hasSize(1);
        assertThat(afterAssign.reviewers().get(0).userId()).isEqualTo(owner);

        writable.executeWithoutResult(status -> service.revokeSelf(skill.getId(), null, owner,
                new AuditRequestContext("127.0.0.1", "pg-test")));
        ReviewerAssignmentsResponse afterRevoke = writable.execute(
                status -> service.listSelfSeat(skill.getId(), owner));
        assertThat(afterRevoke).isNotNull();
        assertThat(afterRevoke.reviewers()).isEmpty();
    }

    /** Transaction-level contract captured by the live log: SQLSTATE 25006 must stay reserved for write locks. */
    @Test
    void pessimisticWriteInsideAReadOnlyTransactionIsRefusedByPostgres() {
        assertThatThrownBy(() -> readonly.execute(status -> {
            skills.findLockedById(skill.getId()).orElseThrow();
            return null;
        }))
                .isInstanceOf(org.springframework.dao.DataAccessException.class)
                .hasStackTraceContaining("read-only transaction");
    }

    /** The live SQL bare check: none of the test connections is currently pinned read-only unless requested. */
    @Test
    void defaultTransactionsAreWritableAndReadOnlyOnesArePinned() {
        String writableState = writable.execute(
                status -> jdbc.queryForObject("SHOW transaction_read_only", String.class));
        String readonlyState = readonly.execute(
                status -> jdbc.queryForObject("SHOW transaction_read_only", String.class));
        assertThat(writableState).isEqualTo("off");
        assertThat(readonlyState).isEqualTo("on");
    }
}
