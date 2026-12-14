# Competency schema cleanup: implementation plan

**Branch:** `feat/competency-pre-refactor` (from `ea8e9a1`)
**Goal:** Remove unused columns, collapse `role_skill` to one row per role, and replace the 32-bit hash in `evidenceid`.
**Order:** tests → code → one build. Then the image. The installer CQL and cossdev come last.

## Decisions (2026-12-14)
- Skill codes are unique across frameworks, so the evidence key stays `((userid), skillid, evidenceid)`.
- `user_role_history.changeid` is kept as it is.

## Changes

### 1. `user_skill_evidence.note`: remove
Written only by the `/private` evidence import; never returned or read.
- `Evidence` loses `note`.
- `CompetencyDao.insertEvidence` / `toEvidence`: stop writing and reading `note`.
- `CompetencyLedger.importExternal`, `CompetencyService.importExternal`: drop the `note` parameter.
- `CompetencyActor.evidenceImport`: stop reading `note`. The request may still carry it; it's ignored.

### 2. `revoked_reason`: return it
`CompetencyActor.profileRead` with `evidence: true` adds `revokedReason` to an evidence entry when it is set.

### 3. `role_skill`: one row per role
New shape:
```sql
CREATE TABLE IF NOT EXISTS sunbird_courses.role_skill (
    framework_id text,
    roleid text,
    role_name text,
    skills set<text>,
    status text,
    version int,
    updated_on timestamp,
    PRIMARY KEY ((framework_id), roleid)
) WITH transactions = {'enabled': 'true'};
```
- `added_on` goes: it was never returned or read.
- The DAO reads and writes `RoleDefinition`, which already holds name, skills, status, version and updatedOn. `RoleSkillRow` goes.
  - `CompetencyDao.rolesOf(frameworkId, ctx): List[RoleDefinition]` replaces `roleRowsOf`.
  - `CompetencyDao.writeRole(frameworkId, r: RoleDefinition, ctx)` replaces `writeRoleSkills` and `deleteRoleSkills`. It's one single-row write, so a role edit is atomic without a batch.
  - `readRoleSkills` keeps its name and `RoleIndex` result. `CompetencyFrameworkUtil` and its test seam are unchanged.
- `CompetencyService.roleRead`, `roleUpsert`, `roleRetire` and `roleImport` work on one `RoleDefinition` per role. The rules stay the same: replace not merge, retired stays retired unless reactivated, version bumps only on a real change, `updated_on` moves only on a change or the first retire.

### 4. `evidenceid`: no 32-bit hash
Format `<occurredOn, 19 digits>:<UUID>`, the same shape as `changeid`.
- COURSE / LEARNING_PATH / ASSESSMENT: `UUID.nameUUIDFromBytes("sourceType|sourceId|batchId")`. It's deterministic, so a replay or a racing duplicate credit still rewrites one row.
- EXTERNAL: a random UUID, so two imported credentials for one skill never overwrite each other.
- `AttainmentRules.evidenceId` keeps its signature; callers don't change.
- Existing rows keep their old IDs. Nothing parses an ID, and duplicates are checked on the source, so mixed formats are safe.

## Tests (written first)
| Spec | New or changed cases |
|---|---|
| `AttainmentRulesSpec` | same source → same ID; different source → different ID; time-ordered as a string; format `^\d{19}:<uuid>$`; EXTERNAL twice → different IDs |
| `RoleHandlingSpec` | the store keys `role_skill` on `(framework_id, roleid)`; one row per role holding the skill set; a failed role write leaves the old role intact (replaces the two half-batch tests); `updated_on` moves on a change and once on retire (on the single row); the `added_on` test is removed |
| `ProfileEvidenceActorTest` (new) | `revokedReason` is returned for a revoked row and absent otherwise; `note` is never returned |
| `AttainmentRulesSpec`, `LedgerSnapshotSpec`, `AssessedSkillsSpec` | `Evidence(...)` built without `note` |

## Build
`mvn -o -Pviewer -pl modules/viewer/actors install` once all code is in.

## Later (not in this change)
- Installer `sunbird_courses.cql` (PR #271): drop `note`, the new `role_skill`.
- cossdev:
  - `ALTER TABLE … DROP note`
  - recreate `role_skill`, folding the existing rows into one row per role
