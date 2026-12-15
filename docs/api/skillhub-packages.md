# SkillHub Package and API Contract — Version 1

**Contract version:** `1` (OpenAPI `info.version: 1.0.0`).

This document is the stable, public contract for **template packages** and the
authorization behaviour of the SkillHub HTTP API. It applies to the web
application (`/api/web/...`), the public API (`/api/v1/...`), and the CLI
compat surface (`/api/cli/v1/...`). Other platforms can build against this
contract without depending on SkillHub's internal implementation.

The package format is compatible with `SKILL.md` packages: a ZIP archive with a
root `SKILL.md` carrying YAML frontmatter, plus supporting files. A published
version is immutable; new content is always a new version.

Machine-readable forms:

- [`skillhub-packages.openapi.yaml`](./skillhub-packages.openapi.yaml) —
  OpenAPI 3.0.3 description of the endpoints in scope.
- [`fixtures/skillhub-packages/`](./fixtures/skillhub-packages/README.md) —
  synthetic JSON request/response samples matching the DTO field names.
- [`authentication.openapi.yaml`](./authentication.openapi.yaml) — bearer and
  session credential rules that apply to every endpoint here.

---

## 1. Package format

### 1.1 Archive shape

- A template is a **ZIP archive** (multipart field `file`, or a `files[]` array
  on the legacy compat publisher).
- All entries are files under the package root. Entry paths follow the shared
  package policy (`SkillPackagePolicy`):
  - relative only (no leading `/` or `\`, no drive/scheme prefix `:`);
  - normalized (`a/./b` and `a/../b` are rejected, not silently rewritten);
  - no path escaping the package root; no `.` or `..` segments;
  - portable aliases rejected (path segments ending with `.` or space, or
    containing control characters).
- A file/directory conflict (a path that is both a file and a parent of another
  entry) is an error.
- Case-insensitive duplicate paths are rejected (`Foo.md` and `foo.md`).
- The internal installer record `.skillhub/metadata.json` is **never** allowed
  in a package. `.skillhub/examples.json` is allowed only with exact casing.
- `SKILL.md` is **required at the package root**. A nested `docs/SKILL.md` is
  not the root manifest; a root file whose name differs only by case is
  canonicalized to `SKILL.md`.

### 1.2 Size and file limits

Default limits from `SkillPackagePolicy` (a deployment may override them, but
the effective values are validated before publish):

| Rule | Limit |
|---|---|
| Maximum files per package | `500` |
| Maximum size of a single file | `10 MiB` (`10 * 1024 * 1024` bytes) |
| Maximum total package size | `100 MiB` (`100 * 1024 * 1024` bytes) |

Exceeding any limit is a validation error (`400`, see §6).

### 1.3 Allowed file extensions

Only these extensions are accepted. A file with another extension produces a
**warning** (not an error) unless it is otherwise malformed; publishing still
requires `confirmWarnings=true`.

- Documentation: `.md .txt .json .yaml .yml .html .css .csv .pdf`
- Configuration and schemas: `.toml .xml .xsd .xsl .dtd .ini .cfg .env`
- Scripts and source: `.js .cjs .mjs .ts .py .sh .rb .go .rs .java .kt .lua .sql .r .bat .ps1 .zsh .bash`
- Images: `.png .jpg .jpeg .svg .gif .webp .ico`
- Office documents: `.doc .xls .ppt .docx .xlsx .pptx`

For known binary/text extensions the content must match the extension
(`SkillPackagePolicy.validateContentMatchesExtension`):
PNG/JPEG/GIF/WebP/ICO/PDF signatures are checked; `.svg` must be UTF-8 text
containing `<svg`; text extensions (`.md .txt .json .yaml .yml .js .cjs .mjs
.ts .py .sh .html .css .csv .toml .xml .xsd .xsl .dtd .ini .cfg .env .rb .go
.rs .java .kt .lua .sql .r .bat .ps1 .zsh .bash`) must be valid UTF-8 without
NUL bytes. A mismatch is a warning.

### 1.4 `SKILL.md` frontmatter

`SKILL.md` starts with a YAML frontmatter block delimited by `---` on its own
line, followed by the Markdown body. Frontmatter is parsed with a safe YAML
loader (`allowDuplicateKeys=false`, max 20 aliases, nesting depth 20, 200 000
code points). A frontmatter that is not a YAML mapping is rejected.

| Field | Location | Required | Notes |
|---|---|---|---|
| `name` | top-level | **yes** | Slug source. Non-empty string. |
| `description` | top-level | **yes** | Non-empty string. |
| `version` | top-level, else `metadata.version` | no (recommended) | Pattern `[A-Za-z0-9][A-Za-z0-9._+-]{0,63}` — deliberately not strict semver (`v19.1`, `2.0`, `yyyyMMdd.HHmmss` are valid). |
| `metadata.display-name` | nested `metadata` | no | String, max `200` chars. Falls back to `name`. |
| `metadata.short-description` | nested `metadata` | no | String, max `200` chars. Falls back to `description`. |
| `metadata.overview` | nested `metadata` | no | String, max `20000` chars by default (deployment-configurable, ceiling `200000`). Falls back to the Markdown body. |
| `x-astron-compliance` | top-level | no | Compliance mappings list, see §1.5. |
| other keys | top-level / nested | no | Preserved in the version metadata snapshot and indexed for search. |

Notes:

- There is **no** `license` frontmatter field in this contract version: the
  parser does not read, validate, or store a license value. Legacy compat
  payloads include a `license` slot on version objects; SkillHub emits `null`.
- `keywords`, `tags`, and `keyword` frontmatter keys (top-level) are treated as
  search keywords when present.
- The version shown by the API is resolved during publish: an explicit
  `version` in the request (CLI/publish field) wins; otherwise the package
  version from frontmatter is used. The API response always reports the
  resolved version.

### 1.5 Compliance metadata (optional)

`x-astron-compliance` is a list of at most `50` mappings:

```yaml
x-astron-compliance:
  - standard: mitre-attack
    version: v19.1
    controlId: T1059
    title: Command and Scripting Interpreter
    evidence:
      - type: packaged-file
        path: scripts/example.sh
```

Each mapping requires `standard` (`[a-z0-9][a-z0-9._-]*`, ≤64), `version` (≤64),
`controlId` (`[A-Za-z0-9][A-Za-z0-9._:-]*`, ≤128); `title` is optional (≤200);
`evidence` is optional (≤10 items, `packaged-file` must reference a packaged
path). Duplicate `(standard, version, controlId)` mappings are rejected.
A valid list is snapshotted on the version and returned as
`complianceSnapshot` on version responses.

### 1.6 Content fingerprint

A version's content identity is computed over its file hashes
(`SkillFingerprint`):

```
fingerprint = "sha256:" + SHA-256( concat( path + ":" + sha256(file) + "\n" )
                                   sorted by path ascending )
```

`path` is the normalized package path (forward slashes); `sha256(file)` is the
lowercase hex SHA-256 of the raw file bytes. The fingerprint is stable across
downloads and is returned by the resolve endpoint; the CLI compares the
fingerprint of the downloaded archive against the resolved value before
installing.

---

## 2. Versioning, immutability, and `latest`

- Every publish creates a **new version record** with its own version string,
  file set, fingerprint, and lifecycle status.
- A **PUBLISHED** version is immutable: its files, metadata snapshot, and
  fingerprint never change in place. Editing a published template means
  publishing a new version (via the edit-proposal flow, §5.4).
- `latest` resolves to:
  - the version referenced by `latestVersionId` **only when that version is
    PUBLISHED**;
  - otherwise `resolveVersion` falls back to the newest PUBLISHED (non-yanked)
    version; when none exists it fails with `404`
    (`error.skill.version.latest.unavailable` or `error.skill.notFound` for a
    template with no published version);
  - `downloadLatest` does **not** fall back across versions: a raw
    `latestVersionId` that points at a non-published version is refused with
    `403 error.skill.access.denied` for anonymous/non-manager callers, while the
    responsible user/manager keeps the preview path. In normal publication
    flows `latestVersionId` keeps pointing at the previous PUBLISHED version
    while a new version is in review, so public `latest` keeps serving it.
- **Yanked** behavior: a version with `yankedAt` set, or a PUBLISHED version
  whose stored download is not ready, is **not installable**. It can no longer
  be resolved or downloaded (`400 error.skill.version.notDownloadable`) and is
  not returned as the latest version. Yanking does not rewrite other versions.
- A **rejected** or **withdrawn** version does not move `latest` and does not
  alter the previously published release. A pending proposal/version never
  becomes visible to anonymous callers and never replaces the published release
  until it is explicitly approved.
- Approval publishes the new version and moves `latest` to it. The previous
  published version remains downloadable by its explicit version number and is
  byte-for-byte unchanged.

Statuses a version can have:
`DRAFT`, `SCANNING`, `SCAN_FAILED`, `UPLOADED`, `PENDING_REVIEW`, `PUBLISHED`,
`REJECTED`, `YANKED`.

Only `PUBLISHED` (and installable) versions are public. All other statuses are
visible only through owner/manager read paths and the review endpoints (an owner
or namespace admin may still preview their own non-published version on the
read paths; anonymous callers cannot).

---

## 3. Access model

| Caller | Public read (search/list/detail/versions/resolve/download) | Submit new template / new version | Edit proposal on a template | Review list/detail/files/download/approve/reject | Reviewer assignment |
|---|---|---|---|---|---|
| **Anonymous** | Published only. Drafts/versions/proposals/reviews are invisible. | 401 | 401 | 401 | 401 |
| **Authenticated submitter** (session or token with `skill:submit`) | Published only | Allowed (subject to namespace permissions and `confirmWarnings`) | Allowed with `skill:submit` and a current `baseVersion` | Only if currently assigned as reviewer | 403 |
| **Assigned reviewer** (per template, evaluated at decision time) | Published only, same as any caller | Same as submitter | Same as submitter | Allowed through session-authenticated review endpoints; can view the review-bound version and download it via `/reviews/{id}/download` | 403 unless also platform admin |
| **Platform admin** (`SUPER_ADMIN`, browser session) | Published only | Allowed | Allowed | May read review tasks; **deciding** a `SKILL_VERSION` task requires being a current assigned reviewer (admin without assignment gets 403) | Allowed (assign/add/remove reviewers) |

Rules that hold for every caller:

- **Anonymous** may search/list templates, read descriptions and detail, list
  only PUBLISHED versions, download the latest published version, GET an
  explicit PUBLISHED version (by number or tag), and resolve published
  versions — via `/api/v1`, `/api/web`, and the `/api/cli/v1` compat routes.
- Anonymous must not see drafts, pending, rejected, uploaded, or scanning
  versions, review tasks, or proposals. A direct download or file request for a
  non-published version is refused (403 or 404) **without revealing any
  content**.
- Anonymous writes are rejected with `401` (or `403` where an identity is
  present but unauthorized).
- An **assigned reviewer's** access to a review-bound (non-published) package
  goes through the review endpoints (`/api/v1/reviews/{id}/download`,
  `/api/v1/reviews/{id}/file`, `/api/v1/reviews/{id}/skill-detail`), never
  through public download URLs.
- **Review and reviewer-assignment actions are session-authenticated only.**
  They are not reachable with client API tokens, at any scope. Client tokens are
  never minted a `review` or `manage` scope.
- A draft/pending-only skill is not discoverable by anonymous callers: the
  public detail/list/download/resolve routes return `404` for it.

### 3.1 API token scopes

Scopes are carried by bearer tokens issued by SkillHub. The relevant scope set:

| Scope | Meaning | Issued in the CLI/default profile? |
|---|---|---|
| `skill:read` | Read user-scoped lists (own skills, own namespaces, subscriptions, repository install plans) and act as the read capability for bearer-authenticated public reads | **yes** (default CLI profile) |
| `skill:submit` | Submit a new template (`POST .../publish`), submit a new version, create an edit proposal (`POST .../proposals`), validate/preview a package, rerelease | **yes** (default CLI profile) |
| `skill:publish-private` | Confirm publication of a PRIVATE skill (`POST .../confirm-publish`) | no |
| `skill:manage` | Owner lifecycle/visibility/label/archive/yank/withdraw-review actions | no |
| `skill:delete` | Hard delete a skill or version | no |
| `token:manage` | Manage API tokens | no |
| `skill:publish` (legacy) | Expanded on use to `skill:submit`, `skill:publish-private`, `skill:manage`, `suite:legacy-write` | no |
| `namespace:read` / `namespace:manage` | Namespace member administration | no (user tokens only) |
| `suite:legacy-write` | Internal suite-bundle legacy writes; never directly issuable | no |

- The default CLI profile is exactly `["skill:read","skill:submit"]`
  (`ApiTokenScopes.CLI_SCOPE_JSON`).
- No `review`, `reviewer`, or `review:manage` scope exists, and none is minted
  for client tokens. `skill:manage` is never part of the CLI/default profile.
- Even a user token that carries `skill:manage` or `token:manage` **cannot**
  reach review or reviewer-assignment routes: those routes are session-only.
- Bearer credentials take precedence over a browser session and an invalid
  bearer never falls back to the session (see
  [`authentication.openapi.yaml`](./authentication.openapi.yaml)).

---

## 4. Endpoint catalogue

All paths below are application-relative. `namespace` and `slug` are path
segments; `version` is the exact version string (URL-encoded when it contains
spaces or non-ASCII characters). Both `/api/v1` and `/api/web` expose the same
public read surface; the CLI uses `/api/cli/v1` for its read/compat calls and
`/api/v1` for proposals.

JSON responses use the platform envelope:

```json
{ "code": 0, "msg": "OK", "data": { }, "timestamp": "2026-01-01T00:00:00Z", "requestId": "req-123" }
```

Errors use the same envelope with `code` equal to the HTTP status and `data:
null`; `errorCode`/`errorArgs` are added when the error is a token-scope or
typed domain error.

### 4.1 Public read endpoints (anonymous allowed, published only)

Anonymous search and public listings (`/api/v1/search`, `/api/v1/skills`,
`/api/web/skills`, and the compat search/list calls) return only templates that
have at least one PUBLISHED, non-yanked version; a draft/pending-only template
is excluded from the result set entirely (not just from its version list).

| Method & path | Purpose |
|---|---|
| `GET /api/v1/search?q=&page=&limit=` | ClawHub-style search (compat). Wrapped in `{results:[...]}`. |
| `GET /api/web/skills?q=&namespace=&source=&label=&include=labels&sort=&page=&size=` | Portal search. `data` is `{items,total,page,size}`. |
| `GET /api/v1/skills?page=&limit=&sort=&include=labels` | ClawHub-style list (`{items,nextCursor}`). |
| `GET /api/cli/v1/skills/search?q=&limit=` | CLI installable search (`{items,total,limit}`); only skills with an installable latest version. |
| `GET /api/v1/skills/{namespace}/{slug}` | Skill detail for the viewer. Anonymous receives only the published headline; `ownerPreviewVersion` is null. |
| `GET /api/web/skills/{namespace}/{slug}` | Same as above. |
| `GET /api/v1/skills/{namespace}/{slug}/versions?page=&size=&downloadableOnly=` | Version list. Anonymous receives only PUBLISHED versions. |
| `GET /api/web/skills/{namespace}/{slug}/versions` | Same. |
| `GET .../versions/{version}` | Version metadata (`SkillVersionDetailResponse`). Non-published is refused for anonymous. |
| `GET .../versions/{version}/download` | Download an explicit PUBLISHED version: `200 application/zip` stream or `302` to a presigned URL. |
| `GET .../versions/{version}/files` | File tree (`SkillFileResponse[]`) of a PUBLISHED version. |
| `GET .../versions/{version}/file?path=` | Raw file bytes of a PUBLISHED version (`application/octet-stream`). |
| `GET .../download` | Download the latest PUBLISHED version (stream or `302`). |
| `GET .../resolve?version=&tag=&hash=` | Resolve a version selector to `{skillId,namespace,slug,version,versionId,fingerprint,matched,downloadUrl}`. |
| `GET .../tags` | List tags. |
| `GET .../tags/{tagName}/download`, `.../files`, `.../file?path=` | Tag-targeted download/file reads; the tag target must be PUBLISHED/installable. |
| `GET .../labels` | Skill labels. |
| `GET /api/v1/labels`, `/api/web/labels` | Label catalogue. |
| `GET /api/cli/v1/skills/{namespace}/{slug}/resolve?version=&skillId=` | CLI resolve (published only). |
| `GET /api/cli/v1/skills/{namespace}/{slug}/download?skillId=` | CLI latest published download (stream). |
| `GET /api/cli/v1/skills/{namespace}/{slug}/versions/{version}/download?skillId=` | CLI explicit published download (stream). |
| `GET /api/v1/resolve?slug=&version=&hash=` | ClawHub compat resolve (published only). |
| `GET /api/v1/resolve/{canonicalSlug}?version=` | ClawHub compat resolve by canonical slug (`namespace--slug` or bare global slug). |
| `GET /api/v1/download?slug=&version=` | ClawHub compat download redirect; validates visibility and that the target version is PUBLISHED/installable, otherwise `404`. |
| `GET /api/v1/download/{canonicalSlug}?version=` | Same, by canonical slug. Unknown, inaccessible, or unpublished target => `404` (no redirect). |
| `GET /api/v1/skills/{canonicalSlug}` | ClawHub compat detail. Returns only the PUBLISHED version; `404` when no PUBLISHED version exists. |
| `GET /api/v1/skills` | ClawHub compat list. |
| `GET /api/v1/skills/{canonicalSlug}/...` | Compat alias for the skill routes above. |
| `GET /api/v1/suites/...`, `/api/v1/resources`, `/api/web/resources` | Suite/resource discovery (public reads as declared by the route policy). |

Anonymous read semantics that must be honoured by servers and clients:

- `.../versions` for anonymous returns only `status=PUBLISHED` items.
- `.../download` (latest) for anonymous yields a PUBLISHED, installable version;
  a raw non-published latest pointer is refused (`403 error.skill.access.denied`)
  with no content and no download-count increment.
- `.../versions/{version}/download` for a non-published version is refused
  (`403` for pending/rejected/uploaded/draft; `403` for scanning/scan-failed/
  yanked when the caller is not the owner/manager) with no content.
- `.../resolve` with an explicit non-published version fails with `404
  error.skill.version.notFound`; an explicit PUBLISHED but not-installable
  (yanked / not download-ready) version fails with `400
  error.skill.version.notDownloadable`. A PUBLISHED explicit version resolves
  normally. Version metadata, file lists, and file reads
  (`.../versions/{version}`, `.../files`, `.../file`) answer the same `404
  error.skill.version.notFound` for non-published versions when the caller
  cannot manage the template.
- A template with no published version at all is `404` (`error.skill.notFound`)
  on public detail/list/download/resolve when it is not owned by the caller.
- `200` download responses carry `Content-Disposition:
  attachment; filename="<display-name>-<version>.zip"` and either the ZIP body
  (`200`, `Content-Type: application/zip`, `Content-Length`) or a `302` with
  `Location` pointing at the presigned object URL. See
  `fixtures/skillhub-packages/download-headers.json`.

### 4.2 Submit a new template or version (existing)

```
POST /api/v1/skills/{namespace}/publish
POST /api/web/skills/{namespace}/publish
POST /api/cli/v1/skills/{namespace}/publish
```

- Auth: authenticated + `skill:submit` (bearer token or session).
- Request: `multipart/form-data`
  - `file` — the ZIP package (required);
  - `visibility` — `PUBLIC`, `NAMESPACE_ONLY`, or `PRIVATE` (required on
    `/api/v1` and `/api/web`; optional, default `PUBLIC` on `/api/cli/v1`);
  - `confirmWarnings` — boolean, default `false`. When extraction produced
    warnings and this is not `true`, the request fails with
    `400 error.skill.publish.precheck.confirmRequired`;
  - `changelog` — optional release note, max 4000 characters
    (`error.skill.publish.changelog.tooLong`);
  - optional portal metadata: `displayName`, `shortDescription`, `overview`,
    `expectedSlug`, `avatarAction`, `avatarUploadId`, `resetPresentation`,
    `skillId` (exact target record when updating a maintained skill).
- Response `200`: `PublishResponse` —
  `{skillId, namespace, slug, version, status, fileCount, totalSize}`. `status`
  is `PENDING_REVIEW` for `PUBLIC`/`NAMESPACE_ONLY` submissions that require
  review, or `UPLOADED` for `PRIVATE`. With designated-reviewer mode enabled
  (the default, see §7) there is no role-based auto-publish: a `SUPER_ADMIN`
  publish of a `PUBLIC`/`NAMESPACE_ONLY` version also creates a
  `PENDING_REVIEW` task and requires an assigned reviewer's approval.
- Also available: `POST /api/v1/skills/package-preview` (`skill:submit`) for
  pre-publish metadata extraction, and
  `POST /api/cli/v1/skills/{namespace}/publish/validate` (dry run).

### 4.3 Edit proposal for an existing template (new)

```
POST /api/v1/skills/{namespace}/{slug}/proposals
POST /api/web/skills/{namespace}/{slug}/proposals
```

- Auth: authenticated + `skill:submit`. Anonymous => `401`; a token without
  `skill:submit` => `403 error.apiToken.scope.missing` with
  `errorArgs: ["skill:submit"]`.
- Request: `multipart/form-data`
  - `file` — the ZIP package of the proposed new version (required);
  - `baseVersion` — the published version the edit is based on (required,
    e.g. `1.0.0`);
  - `confirmWarnings` — boolean, default `false`;
  - `changelog` — optional, max 4000 characters.
- Behaviour: creates a **PENDING_REVIEW** version under the existing template
  against `baseVersion`. It does **not** change the published version or
  `latest`.
- `baseVersion` is required and must equal the template's current latest
  published version string, otherwise the request fails with
  `409 error.skill.proposal.staleBase` and nothing is changed. Any
  authenticated user may propose; ownership and namespace roles are not
  required. The proposed version number must be new (`400
  error.skill.version.exists` otherwise) and the package `name` must match the
  template slug (`400 error.skill.proposal.slugMismatch`). Proposals to a
  private template are refused (`400 error.skill.proposal.private`).
- Response `200`: the existing publish response shape
  (`PublishResponse`) with `status: "PENDING_REVIEW"` — `{skillId, namespace,
  slug, version, status, fileCount, totalSize}`.
- A subsequent approval publishes the proposed version as a NEW version and
  moves `latest`; the prior published version stays immutable and downloadable
  by its version number.

### 4.4 Review workflow (session-authenticated; not token-reachable)

```
GET  /api/v1/reviews?status=PENDING&namespaceId=&q=&page=&size=
GET  /api/v1/reviews/{id}
GET  /api/v1/reviews/{id}/skill-detail
GET  /api/v1/reviews/{id}/download
GET  /api/v1/reviews/{id}/file?path=&preview=
POST /api/v1/reviews/{id}/approve     body: { "comment": "..." }   (comment optional)
POST /api/v1/reviews/{id}/reject      body: { "comment": "..." }   (comment REQUIRED)
POST /api/v1/reviews/{id}/withdraw
```

The `/api/web/reviews/...` routes are equivalent.

- Auth: browser session only. Client API tokens are rejected regardless of
  scope; review actions are never reachable with `skill:read`/`skill:submit`
  (or any other token scope).
- Only the **current assigned reviewers** of the template (evaluated at decision
  time) may decide a `SKILL_VERSION` task. An administrator without an
  assignment gets `403`. The author of the proposal may decide only if they are
  in the reviewer list for that template, and only by an explicit decision —
  there is no automatic approval.
- A double decision fails (the task is no longer `PENDING`); a stale base at
  approval fails with `409 review.approve.staleBase` and leaves the published
  release and `latest` unchanged. A reviewer who was revoked or removed from
  the list before deciding gets `403 review.no_permission`; adding or removing
  reviewers applies immediately to pending tasks.
- Platform oversight (`SUPER_ADMIN`, `SKILL_ADMIN`) may read the review center
  and review detail, but only a currently assigned reviewer may approve or
  return a `SKILL_VERSION` task.
- `approve` body `{comment?}`; `reject` body `{comment}` — a return/comment is
  required for rejection (`400` when missing/blank).
- List response `data`: `PageResponse<ReviewTaskResponse>` (`{items,total,page,
  size}`); each item has the fields listed in
  `fixtures/skillhub-packages/review-task.json` shape (see `ReviewTaskResponse`).
- Review-bound package access (for the assigned reviewer) is through
  `/reviews/{id}/download` and `/reviews/{id}/file`, not through public
  download URLs.
- Auto-publication (`TeamAutoPublicationPolicy`/`TeamAutoPublicationService`)
  is disabled when designated-reviewer mode is on; automatic eligibility is
  never captured for new submissions and `approveAutomatically` is a no-op.
- Approval publishes a **new** version and moves `latest` to it; the previous
  published version row, its files and its fingerprint are not modified and
  remain downloadable by explicit version number.
- The reviewer sees added/changed/removed files in the review detail
  comparison against the published base version (for an assigned reviewer
  without any namespace role as well).

### 4.5 Reviewer assignment (session only)

Admin routes (`SUPER_ADMIN` and `REVIEWER_MANAGER` browser sessions):

```
GET    /api/v1/admin/review-templates/{skillId}/reviewers
POST   /api/v1/admin/review-templates/{skillId}/reviewers      body: { "userId": "alice" }
DELETE /api/v1/admin/review-templates/{skillId}/reviewers/{userId}
```

Self-service routes for the responsible user (`isResponsiblePublisher`) of the template:

```
POST   /api/web/skills/id/{skillId}/reviewers/self             body: {} or { "userId": "<self>" }
DELETE /api/web/skills/id/{skillId}/reviewers/self
POST   /api/v1/skills/id/{skillId}/reviewers/self              body: {} or { "userId": "<self>" }
DELETE /api/v1/skills/id/{skillId}/reviewers/self
```

- Auth: browser session only. **Not** available via client API tokens (not even
  a token with `skill:manage`/`token:manage`): the admin routes live under the
  session-only `/api/v1/admin/**` surface and the self routes are declared in
  `SESSION_ONLY_ROUTES`, refused with `error.apiToken.endpoint.unsupported` for
  every token scope. Review/manage authority is never minted into a client
  token.
- Admin `GET` response `200`, `data`:
  `{ "skillId": 42, "reviewers": [ { "userId": "alice", "displayName": "Alice", "assignedBy": "carol", "assignedAt": "2026-01-01T00:00:00Z" } ] }`.
- Admin `POST` adds (or keeps) the reviewer and returns the same shape;
  `DELETE` removes the reviewer and returns the same shape.
- Self `POST` assigns the caller as reviewer and `DELETE` revokes the caller;
  the response has the same `ReviewAssignmentEnvelope` shape and only reports
  the caller's own seat. Naming any user other than the caller, or calling as
  a user who is not responsible for the skill, answers `403`. Reviewer managers
  and platform administrators keep using the admin routes unchanged.
- The self route mirrors the UI entry point «Назначить себя ревьювером» on the
  skill page; the same web fixture is used for browser and API scenarios.
- Revoking the last active reviewer runs the revoke-triggered system
  auto-publication of the newest pending submission on the current published
  base (`ReviewDecisionMethod.SYSTEM_AUTOMATIC`, audit
  `REVIEWER_REVOKED_AUTOPUBLISH`); a concurrent assign under the skill lock
  wins and prevents it.
- The list is per template (`skillId`) and applies to the first and every
  subsequent version of that template.

### 4.6 Compat/CLI aliases

- `/api/cli/v1/skills/search` — CLI search, only skills with an installable
  published latest version.
- `/api/cli/v1/skills/{namespace}/{slug}/resolve` — published resolution.
- `/api/cli/v1/skills/{namespace}/{slug}/download` and
  `.../versions/{version}/download` — published download (stream).
- `/api/cli/v1/skills/{namespace}/publish` — submit (requires `skill:submit`).
- `/api/cli/v1/skills/{namespace}/{slug}` `DELETE` — remote delete
  (`skill:delete`).
- `/api/v1/search`, `/api/v1/resolve[/{slug}]`, `/api/v1/download[/{slug}]`,
  `/api/v1/skills/{canonicalSlug}` — ClawHub compatibility surface; published
  reads only. `download`/`download/{slug}` validate that the resolved target is
  a visible, PUBLISHED, installable version and answer `404` otherwise (no
  redirect that would leak or later succeed for an unpublished version).

---

## 5. Status and error semantics

| HTTP | When | Envelope `msg` / `errorCode` |
|---|---|---|
| `401` | Anonymous write or review/admin access with no identity; invalid/expired bearer | `error.auth.required` |
| `403` | Authenticated but not allowed: private/namespace-only skill for anonymous/non-member, non-published version for anonymous, token missing required scope | `error.forbidden`; `error.skill.access.denied`; `error.apiToken.scope.missing` (with `errorArgs:[scope]`) |
| `404` | Unknown namespace/slug; a skill with no published version on a public read; unpublished/unknown target on compat download; unreadable slug candidate | `error.skill.notFound` |
| `404` | Non-published version metadata/files/file read/resolve for a caller who cannot manage the template; no published version for a latest resolve | `error.skill.version.notFound`; `error.skill.version.latest.unavailable` |
| `409` | Ambiguous slug selection (`error.skill.selectionRequired`); stale `baseVersion` at proposal (`error.skill.proposal.staleBase`) or approval (`review.approve.staleBase`); concurrent update (`error.request.conflict`) | conflict |
| `400` | Invalid package/frontmatter/limits; version not downloadable/yanked (`error.skill.version.notDownloadable`); missing warnings confirmation; invalid/absent `baseVersion` (`error.skill.proposal.baseRequired`, `error.skill.proposal.slugMismatch`); proposal to a private template (`error.skill.proposal.private`); missing reject comment (`review.reject.commentRequired`) | validation/domain errors |
| `429` | Rate limit exceeded | `error.request.rateLimited` |

Anonymous must never receive package content, version metadata, or a redirect
for a non-published version: the response is a `403` or `404` with the standard
error envelope and no `data`.

---

## 6. Fixture index

All fixtures are synthetic (`global/example-template`, users `alice`, `bob`,
`carol`, domains `example.com` / `example.invalid`). See
[`fixtures/skillhub-packages/README.md`](./fixtures/skillhub-packages/README.md)
for positive/negative classification and field-set notes.


---

## 7. Deployment switches for these features

| Property | Env / default | Effect |
|---|---|---|
| `skillhub.review.designated-reviewers-enabled` | `SKILLHUB_REVIEW_DESIGNATED_REVIEWERS_ENABLED`, default `true` | Enables designated-reviewer publication: per-template reviewer list, assigned-only decisions, one explicit approval, stale-base conflict, no automatic publication and no role-based publish bypass. Set `false` to keep stock namespace review rules. |
| `skillhub.auth.enterprise.ldap.jit-provisioning-enabled` | `SKILLHUB_AUTH_ENTERPRISE_LDAP_JIT_PROVISIONING_ENABLED`, default `true` | Enables first-login provisioning for a verified OpenLDAP assertion, only when LDAP is enabled, the organization is allowlisted, and an active OpenLDAP connection is used. Disable to require manual pre-registration. |
| `skillhub.auth.enterprise.ldap.stable-identifier-attribute` | `SKILLHUB_AUTH_ENTERPRISE_LDAP_STABLE_IDENTIFIER_ATTRIBUTE`, default `entryUUID` | Directory attribute carrying the stable subject identifier for OpenLDAP connections (for example `ipaUniqueID`). Strictly canonicalized, exactly one value required; `uid`, `mail`, `email`, `userPrincipalName`, `sAMAccountName`, `cn`, `displayName` and `objectGUID` are rejected as substitutes. The AD `objectGUID` branch is unchanged. |
| `skillhub.auth.enterprise.ldap.allowed-organizations` | `SKILLHUB_AUTH_ENTERPRISE_LDAP_ALLOWED_ORGANIZATIONS` | Organization slug allowlist; JIT and LDAP login are effective only inside it. |
| `skillhub.auth.enterprise.ldap.group-base-dn` | `SKILLHUB_AUTH_ENTERPRISE_LDAP_GROUP_BASE_DN`, default derived | Base DN searched from the group side when the user entry carries no `memberOf` attribute. Empty derives `cn=groups,...` from a `cn=users,...` user base; when no group base can be derived, only `memberOf` is read and an absent attribute grants no role (fail-closed for the role, never for sign-in). |
| `skillhub.auth.enterprise.ldap.role-group-entries` | `SKILLHUB_AUTH_ENTERPRISE_LDAP_ROLE_GROUP_ENTRIES` | Semicolon-separated `<group|DN>=<ROLE>` mappings applied at LDAP sign-in. A bare name matches the group's `cn` case-insensitively, a DN matches the whole group DN. A mapped role is written to `user_role_binding` with `grant_source='ldap'` (`V148__role_binding_grant_source.sql`); `SUPER_ADMIN` is rejected, so a directory group can never grant it. |

### Directory groups to persistent roles

With `role-group-entries` configured, each LDAP sign-in reads the group membership inside the
same `issueSession` transaction and synchronizes the mapped roles before the principal is built.
Group membership comes from `memberOf` on the user entry; without it, the group side is searched
with `(|(&(objectClass=groupofnames)(member=<userdn>))(&(objectClass=posixgroup)(memberUid=<uid>)))`
under the group base. A granted role creates an `ldap`-managed binding; leaving the group removes
only that role's `ldap`-managed binding on the next sign-in. Manual bindings are never overwritten:
when a role is granted both manually and by a group, the manual row stays and survives group exit,
and `PUT /api/v1/admin/users/{userId}/role` manages manual bindings only. Account merge carries the
bindings' `grant_source`; a manual grant wins over an `ldap`-managed duplicate. Revocation from a
group applies at the next sign-in or when the server session expires
(`SERVER_SERVLET_SESSION_TIMEOUT`, default `8h`); per-user session invalidation is not implemented.
If the directory groups cannot be read at sign-in, the LDAP-managed role is not granted (and a stale
one is removed), it returns on the next sign-in with a successful group read, and the sign-in itself
still succeeds.

Reviewer assignment is performed by the platform administrator role
(`SUPER_ADMIN`) through `/api/v1/admin/review-templates/{skillId}/reviewers`.
The schema additions are in `V146__template_reviewer_assignments.sql`
(`skill_reviewer_assignment` table and `review_task.base_version_id`) and
`V148__role_binding_grant_source.sql` (`user_role_binding.grant_source`).
