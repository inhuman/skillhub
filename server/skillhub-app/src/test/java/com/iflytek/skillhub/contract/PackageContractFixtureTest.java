package com.iflytek.skillhub.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.iflytek.skillhub.dto.PublishResponse;
import com.iflytek.skillhub.dto.ResolveVersionResponse;
import com.iflytek.skillhub.dto.ReviewTaskResponse;
import com.iflytek.skillhub.dto.SkillDetailResponse;
import com.iflytek.skillhub.dto.SkillVersionResponse;
import java.lang.reflect.RecordComponent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * Guards the published contract version 1 artifacts: synthetic JSON fixtures must parse, carry the
 * contract marker, and use the same field names as the server DTO records. The docs tree lives
 * outside the Maven module, so the test is skipped when it is not mounted.
 */
class PackageContractFixtureTest {
    private static final int CONTRACT_VERSION = 1;
    private final ObjectMapper objectMapper = new ObjectMapper();

    private Path docsApi() {
        String configured = System.getProperty("skillhub.docs.api",
                System.getenv("SKILLHUB_DOCS_API"));
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured);
        }
        Path cursor = Path.of("").toAbsolutePath();
        while (cursor != null) {
            Path candidate = cursor.resolve("docs/api");
            if (Files.isDirectory(candidate.resolve("fixtures/skillhub-packages"))) {
                return candidate;
            }
            cursor = cursor.getParent();
        }
        return null;
    }

    private Path fixtureDir() {
        Path docs = docsApi();
        assumeTrue(docs != null, "docs/api fixtures are not mounted in this environment");
        return docs.resolve("fixtures/skillhub-packages");
    }

    @Test
    void everyFixtureParsesAndDeclaresContractVersionOne() throws Exception {
        Path dir = fixtureDir();
        try (Stream<Path> files = Files.list(dir)) {
            List<Path> jsonFiles = files.filter(path -> path.toString().endsWith(".json")).sorted().toList();
            assertFalse(jsonFiles.isEmpty(), "expected contract fixtures");
            for (Path file : jsonFiles) {
                JsonNode root = objectMapper.readTree(file.toFile());
                assertTrue(root.has("contractVersion"), file.getFileName() + " must carry contractVersion");
                assertEquals(CONTRACT_VERSION, root.get("contractVersion").asInt(), file.getFileName().toString());
                assertTrue(root.has("notes"), file.getFileName() + " must explain positive/negative intent");
            }
        }
    }

    @Test
    void searchAndDetailFixturesUseActualDtoFieldNames() throws Exception {
        Path dir = fixtureDir();
        JsonNode search = objectMapper.readTree(dir.resolve("search-anonymous.json").toFile())
                .at("/response/body/data/items/0");
        assertFalse(search.isMissingNode());
        for (String field : fieldsOf(com.iflytek.skillhub.dto.SkillSummaryResponse.class)) {
            assertTrue(search.has(field), "search fixture is missing SkillSummaryResponse field " + field);
        }
        assertTrue(search.get("ownerPreviewVersion").isNull(), "anonymous search must not expose an owner preview");

        JsonNode detail = objectMapper.readTree(dir.resolve("skill-detail-anonymous.json").toFile())
                .at("/response/body/data");
        for (String field : fieldsOf(SkillDetailResponse.class)) {
            assertTrue(detail.has(field), "detail fixture is missing SkillDetailResponse field " + field);
        }
        assertTrue(detail.get("ownerPreviewVersion").isNull(), "anonymous detail must not expose an owner preview");
        assertEquals("PUBLISHED", detail.get("resolutionMode").asText());
        assertFalse(detail.get("canManageLifecycle").asBoolean());
    }

    @Test
    void versionsResolveProposalAndReviewFixturesUseActualDtoFieldNames() throws Exception {
        Path dir = fixtureDir();
        JsonNode version = objectMapper.readTree(dir.resolve("versions-published.json").toFile())
                .at("/response/body/data/items/0");
        for (String field : fieldsOf(SkillVersionResponse.class)) {
            assertTrue(version.has(field), "version fixture is missing SkillVersionResponse field " + field);
        }
        assertEquals("PUBLISHED", version.get("status").asText());
        assertTrue(version.get("downloadAvailable").asBoolean());

        JsonNode resolved = objectMapper.readTree(dir.resolve("version-resolve.json").toFile())
                .at("/response/body/data");
        for (String field : fieldsOf(ResolveVersionResponse.class)) {
            assertTrue(resolved.has(field), "resolve fixture is missing ResolveVersionResponse field " + field);
        }
        assertTrue(resolved.get("fingerprint").asText().startsWith("sha256:"));

        JsonNode proposal = objectMapper.readTree(dir.resolve("proposal-response.json").toFile())
                .at("/response/body/data");
        for (String field : fieldsOf(PublishResponse.class)) {
            assertTrue(proposal.has(field), "proposal response is missing PublishResponse field " + field);
        }
        assertEquals("PENDING_REVIEW", proposal.get("status").asText());

        JsonNode request = objectMapper.readTree(dir.resolve("proposal-request.json").toFile());
        JsonNode fields = request.at("/request/multipart/fields");
        assertTrue(fields.has("file") && fields.has("baseVersion"), "proposal request documents file + baseVersion");
        assertTrue(fields.get("file").path("required").asBoolean());
        assertTrue(fields.get("baseVersion").path("required").asBoolean());

        JsonNode review = objectMapper.readTree(dir.resolve("review-task.json").toFile())
                .at("/response/body/data/items/0");
        for (String field : fieldsOf(ReviewTaskResponse.class)) {
            assertTrue(review.has(field), "review fixture is missing ReviewTaskResponse field " + field);
        }
        assertEquals("SKILL_VERSION", review.get("subjectType").asText());

        JsonNode approve = objectMapper.readTree(dir.resolve("review-approve.json").toFile())
                .at("/response/body/data");
        for (String field : fieldsOf(ReviewTaskResponse.class)) {
            assertTrue(approve.has(field), "approve fixture is missing ReviewTaskResponse field " + field);
        }
        assertEquals("APPROVED", approve.get("status").asText());
        assertEquals("HUMAN", approve.get("decisionMethod").asText());

        JsonNode assignment = objectMapper.readTree(dir.resolve("review-assignment.json").toFile())
                .at("/response/body/data");
        assertEquals(101, assignment.get("skillId").asInt());
        JsonNode reviewer = assignment.get("reviewers").get(0);
        for (String field : List.of("userId", "displayName", "assignedBy", "assignedAt")) {
            assertTrue(reviewer.has(field), "review assignment reviewer is missing " + field);
        }

        // Self-assignment uses the same envelope and the same caller-seat fields as the admin list.
        JsonNode self = objectMapper.readTree(dir.resolve("review-self-assignment.json").toFile())
                .at("/response/body/data");
        assertEquals(assignment.get("skillId").asInt(), self.get("skillId").asInt());
        JsonNode selfReviewer = self.get("reviewers").get(0);
        for (String field : List.of("userId", "displayName", "assignedBy", "assignedAt")) {
            assertTrue(selfReviewer.has(field), "self assignment reviewer is missing " + field);
        }
        assertEquals("alice", selfReviewer.get("userId").asText());
        assertEquals("alice", selfReviewer.get("assignedBy").asText(),
                "self assignment records the caller as the assigner");
    }

    @Test
    void negativeFixturesNeverCarryContentAndAnonymousWritesAreRefused() throws Exception {
        Path dir = fixtureDir();
        JsonNode unpublished = objectMapper.readTree(dir.resolve("error-unpublished.json").toFile());
        assertTrue(unpublished.path("negative").asBoolean());
        for (JsonNode scenario : unpublished.get("cases")) {
            int status = scenario.at("/response/status").asInt();
            assertTrue(status == 403 || status == 404 || status == 400, "unexpected refusal status " + status);
            assertTrue(scenario.at("/response/body/data").isNull(), "refusal must not carry data");
            assertFalse(scenario.at("/response/headers").has("Location"), "refusal must not redirect");
        }

        JsonNode writes = objectMapper.readTree(dir.resolve("error-anonymous-write.json").toFile());
        assertTrue(writes.path("negative").asBoolean());
        for (JsonNode scenario : writes.get("cases")) {
            int status = scenario.at("/response/status").asInt();
            assertTrue(status == 401 || status == 403, "write refusal must be 401/403, got " + status);
            assertTrue(scenario.at("/response/body/data").isNull());
        }
    }

    @Test
    void openApiDocumentDeclaresContractVersionOneAndCoversReviewerAndProposalRoutes() throws Exception {
        Path docs = docsApi();
        assumeTrue(docs != null, "docs/api is not mounted in this environment");
        Path openapi = docs.resolve("skillhub-packages.openapi.yaml");
        assertTrue(Files.exists(openapi), "missing skillhub-packages.openapi.yaml");
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> document = new Yaml().load(Files.readString(openapi));
        assertNotNull(document);
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> info = (java.util.Map<String, Object>) document.get("info");
        assertEquals("1.0.0", info.get("version"));
        assertEquals("3.0.3", document.get("openapi"));
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> paths = (java.util.Map<String, Object>) document.get("paths");
        for (String required : List.of(
                "/api/v1/skills/{namespace}/{slug}",
                "/api/v1/skills/{namespace}/{slug}/versions",
                "/api/v1/skills/{namespace}/{slug}/download",
                "/api/v1/skills/{namespace}/{slug}/versions/{version}/download",
                "/api/v1/skills/{namespace}/{slug}/resolve",
                "/api/v1/skills/{namespace}/{slug}/proposals",
                "/api/web/skills/{namespace}/{slug}/proposals",
                "/api/v1/reviews",
                "/api/v1/reviews/{id}",
                "/api/v1/reviews/{id}/skill-detail",
                "/api/v1/reviews/{id}/download",
                "/api/v1/reviews/{id}/approve",
                "/api/v1/reviews/{id}/reject",
                "/api/v1/admin/review-templates/{skillId}/reviewers",
                "/api/v1/admin/review-templates/{skillId}/reviewers/{userId}",
                "/api/v1/skills/id/{skillId}/reviewers/self",
                "/api/web/skills/id/{skillId}/reviewers/self",
                "/api/v1/download/{canonicalSlug}",
                "/api/v1/resolve/{canonicalSlug}",
                "/api/v1/skills/{canonicalSlug}")) {
            assertTrue(paths.containsKey(required), "OpenAPI is missing " + required);
        }
        String narrative = Files.readString(docs.resolve("skillhub-packages.md"));
        assertTrue(narrative.contains("Contract version:** `1`"));
        assertTrue(narrative.contains("skill:submit"));
        assertTrue(narrative.contains("baseVersion"));
        assertTrue(narrative.contains("409"));
    }

    /**
     * Field names always serialized by the DTO. Record components annotated with
     * {@code @JsonInclude(NON_NULL)} may legitimately be omitted from a payload, so they are
     * checked only when present in the fixture.
     */
    private static Set<String> fieldsOf(Class<? extends Record> type) {
        return new HashSet<>(Arrays.stream(type.getRecordComponents())
                .filter(component -> !component.getAccessor().isAnnotationPresent(
                        com.fasterxml.jackson.annotation.JsonInclude.class))
                .map(RecordComponent::getName)
                .toList());
    }
}
