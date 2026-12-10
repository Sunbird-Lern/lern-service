# Competency Framework — API & DB Changes

Branch: `feat/competency-framework-design`. Controller: `CompetencyController` → `CompetencyActor` (`/competency-actor`).

## New API Endpoints

### Learner (user id taken from the token)

| Method | Path | Purpose |
|---|---|---|
| POST | `/v1/skill/profile/read` | Learner's held skills |
| POST | `/v1/skill/gap/read` | Gap for the current role and every target role, each entry with its `frameworkId`; `frameworkId` in the request limits it to one framework |
| POST | `/v1/skill/recommend` | Content recommended to close the gap |
| POST | `/v1/skill/role/update` | Learner sets own target roles in one framework (`frameworkId`; defaults to the current role's framework, else the learner's only one) |
| POST | `/v1/skill/coverage/read` | Skill coverage of a programme (authoring check) |
| GET | `/v1/competency/role/list/:frameworkId` | Live roles → skill map and role names, from `role_skill` only (no Knowlg call); 404 when the framework has no roles |
| POST | `/v1/skill/role/history` | Learner's own role assignment history, newest first |

### Role authoring (admin only — checked in controller against the user token)

| Method | Path | Purpose |
|---|---|---|
| POST | `/v1/competency/role/read` | Roles as authored, including retired; each role carries `updatedOn` |
| POST | `/v1/competency/role/upsert` | Replace one role's full skill set (`reactivate: true` brings back a retired role) |
| POST | `/v1/competency/role/retire` | Retire a role (never deleted) |
| POST | `/v1/competency/role/import` | Bulk import of the role × skill matrix (`dryRun` supported) |
| POST | `/v1/competency/role/assign` | Assign a learner's current role |
| POST | `/v1/competency/role/history/user` | One learner's role assignment history (`historyUserId`), newest first |

Role history responses: `{ userId, count, history: [{ frameworkId, assignedRole, targetRoles, source, changedBy, changedOn }] }`. `changedBy` is the caller's user id from the token, set by the controller on `role/update` and `role/assign`; it is null for `/private` HRMS writes, which are identified by `source = HRMS`.

### Optional — internal admin and operations (viewer module only, not exposed in the `lern` runtime)

Not needed for the creation or learner flow. Used only for the cases below.

| Method | Path | Purpose | Needed when |
|---|---|---|---|
| POST | `/private/v1/skill/role/update` | Set any learner's assigned/target roles | An HR system feeds role assignments |
| POST | `/private/v1/skill/evidence/import` | Import external evidence | Skills earned outside the platform are credited |
| POST | `/private/v1/skill/evidence/revoke` | Revoke an evidence row | A recorded skill must be withdrawn |
| POST | `/private/v1/skill/reproject` | Re-derive a learner's evidence from their enrolments and attempts | A course was retagged with skills after learners completed it |
| POST | `/private/v1/competency/cache/invalidate` | Drop cached framework metadata | A framework republish must show before the 1-hour cache expires |

Learner and role-authoring routes are declared in both `modules/viewer/service/conf/routes` and `modules/lern/service/conf/routes`.

## DB Changes

Keyspace: `sunbird_courses`. Schema file: `modules/viewer/actors/src/main/resources/competency.cql` (applied locally by `scripts/init-yugabyte.sh`; still to be ported to `sunbird-spark-installer`).

### New tables

| Table | Primary key | Holds |
|---|---|---|
| `user_skill_evidence` | `((userid), skillid, evidenceid)` | Append-only evidence ledger (course, assessment, learning path, external). Only `revoked` is updated. A skill is held while it has a non-revoked row; the profile is computed from this table on read |
| `role_skill` | `(framework_id, roleid, skillid)` | Role → required leaf skills (source of truth); `role_name`, `status`, `version`, `added_on` (when the skill was first required), `updated_on` (when the role last changed: skills added or removed, renamed, retired, reactivated; same on every row of a role) |
| `user_role` | `((userid), framework_id)` | One row per learner per framework: `target_roles` for that framework, and `assigned_role` on at most one row (the learner's single current role) |
| `user_role_history` | `((userid), changeid)` | Append-only log of `user_role` writes that changed the assignment: `assigned_role`, `target_roles`, `source`, `changed_by`, `changed_on`. `changeid` is `<zero-padded millis>:<uuid>`, newest first |

### Altered tables

| Table | Change |
|---|---|
| `user_enrolments` | `ADD optional_nodes set<text>`, `ADD optionality_computed boolean` |

`optional_nodes` already exists on `main` (Learning Path work); the script re-states both columns so a fresh environment gets them in one pass.
