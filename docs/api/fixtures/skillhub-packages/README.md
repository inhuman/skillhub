# SkillHub packages contract fixtures

Synthetic fixtures for **contract version 1** of the template package and API
contract (`docs/api/skillhub-packages.md`). All values are synthetic:
`global/example-template`, users `alice`, `bob`, `carol`, domains
`example.com` / `example.invalid`.

Each fixture is a JSON document with a `contractVersion` field (`1`) and a
`request`/`response` pair (or `cases` for negative matrices). Field names match
the actual server DTOs (`SkillSummaryResponse`, `SkillDetailResponse`,
`SkillVersionResponse`, `PublishResponse`, `ResolveVersionResponse`,
`ReviewTaskResponse`); fixtures are parsed by
`server/skillhub-app/src/test/java/com/iflytek/skillhub/contract/PackageContractFixtureTest.java`.

| File | Kind | What it demonstrates |
|---|---|---|
| `search-anonymous.json` | positive | Anonymous portal search returns only published templates; `ownerPreviewVersion` is null. |
| `skill-detail-anonymous.json` | positive | Anonymous detail exposes only the published headline. |
| `versions-published.json` | positive | Anonymous version list contains PUBLISHED versions only. |
| `download-headers.json` | positive | Published download: `200` ZIP stream headers or `302` presigned `Location`. |
| `version-resolve.json` | positive | Explicit PUBLISHED version resolves with fingerprint and download URL. |
| `proposal-request.json` | positive (request) | Multipart fields for creating an edit proposal: `file` (required), `baseVersion` (required), `confirmWarnings`, `changelog`. |
| `proposal-response.json` | positive | Edit proposal response: publish response shape with `status: PENDING_REVIEW`; published/latest unchanged. |
| `review-task.json` | positive | Review queue item shape for an assigned reviewer session. |
| `review-assignment.json` | positive | Admin reviewer assignment `GET`/`POST`/`DELETE` and response `{skillId, reviewers:[{userId, displayName, assignedBy, assignedAt}]}`. |
| `review-self-assignment.json` | positive | Owner self-assignment `POST`/`DELETE` on `/api/web` and `/api/v1` `skills/id/{skillId}/reviewers/self`; same `ReviewAssignmentEnvelope`, caller's own seat only. |
| `review-approve.json` | positive | Reviewer approval (`comment` optional) publishes a new version and moves `latest`. |
| `review-reject.json` | positive + negative variant | Reviewer rejection requires `comment`; rejection does not move published/latest. |
| `error-unpublished.json` | **negative** | Anonymous access to non-published versions: 403 no content (latest pointer / explicit download), 400 not published (resolve), 404 no published version (detail / compat download). |
| `error-anonymous-write.json` | **negative** | Anonymous writes: 401 at the security layer; token missing `skill:submit`: 403 `error.apiToken.scope.missing`; review, self-assignment and admin reviewer-assignment routes session-only and refused for every token scope (`error.apiToken.endpoint.unsupported`); self-assignment non-owner and naming another user: 403. |

## Field notes

- `SkillDetailResponse.ownerPreviewVersion` is `null` for anonymous callers;
  `ownerPreviewReviewComment` is likewise `null`.
- `SkillVersionResponse.downloadAvailable` is `true` only for a PUBLISHED,
  installable version (`SkillInstallability`).
- `PublishResponse.status` is one of the version lifecycle statuses; a
  proposal or review-bound submission reports `PENDING_REVIEW`.
- `ReviewTaskResponse.reviewedBy`/`reviewComment`/`reviewedAt` are `null` while
  the task is `PENDING`; `canReview` reflects the current caller's reviewer
  assignment at decision time.
- Compat payloads (`/api/v1/search`, `/api/v1/skills/{canonicalSlug}`) expose
  the published version only; the compat `license` slot is `null` (no license
  field exists in this contract version).
- Error bodies use `{code,msg,data:null,timestamp,requestId}`; token-scope
  errors add `errorCode` and `errorArgs`.
- Self-assignment (`review-self-assignment.json`) shares
  `ReviewAssignmentEnvelope` with the admin routes and is session-only; the
  spirit of «Назначить себя ревьювером» is one API/UI contract.
