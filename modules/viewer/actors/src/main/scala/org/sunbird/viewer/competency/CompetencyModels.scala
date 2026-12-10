package org.sunbird.viewer.competency

/**
 * Resolved, cached vocabulary of one competency framework.
 *
 * Skills are the terms of the framework's last category by `index`, and `skillField` is that
 * category's code: the field content carries its skill tags in. `leaves` is what every lookup is
 * checked against. `roleSkills` maps a
 * role code (from `role_skill`) to the leaf skills it requires, RETIRED roles included so anyone
 * holding one is still measured; `retiredRoles` names them. Both are empty in the cached vocabulary
 * and filled per request by `CompetencyFrameworkUtil.withRoles`.
 */
case class CompetencyMeta(frameworkId: String,
                          skillField: String,
                          leaves: Set[String],
                          depth: Int,
                          roleSkills: Map[String, Set[String]],
                          claimsByNode: Map[String, List[String]],
                          retiredRoles: Set[String] = Set.empty) {

  /** Roles that may still be offered or assigned. */
  def liveRoleSkills: Map[String, Set[String]] = roleSkills -- retiredRoles

  def isLeaf(code: String): Boolean = code != null && leaves.contains(code)

  /** Leaf skills one role requires. Empty when the role is unknown or declares none. */
  def skillsOf(roleId: String): Set[String] =
    if (roleId == null) Set.empty else roleSkills.getOrElse(roleId, Set.empty)

  def claimsOf(nodeId: String): List[String] = claimsByNode.getOrElse(nodeId, Nil)

  /**
   * A framework that resolved no leaves cannot credit anything, so callers treat it as
   * unresolvable and surface it rather than crediting silently.
   *
   * Deliberately not "declares no roles": roles are optional, the tree is not.
   */
  def isEmpty: Boolean = leaves.isEmpty
}

object CompetencyMeta {
  val empty: CompetencyMeta = CompetencyMeta("", "", Set.empty, 0, Map.empty, Map.empty)
}

/**
 * One immutable fact in the ledger.
 *
 * A row exists only for a skill the learner earned. Nothing is appended for an attempted but
 * unearned skill, because the profile reads held as "a live row exists".
 */
case class Evidence(userId: String,
                    skillId: String,
                    evidenceId: String,
                    frameworkId: String,
                    sourceType: String,
                    sourceId: String,
                    batchId: String,
                    score: Option[Double],
                    maxScore: Option[Double],
                    issuerId: Option[String],
                    note: Option[String],
                    occurredOn: Long,
                    revoked: Boolean = false,
                    revokedReason: Option[String] = None)

object SourceType {
  val COURSE = "COURSE"
  val ASSESSMENT = "ASSESSMENT"
  val LEARNING_PATH = "LEARNING_PATH"
  val EXTERNAL = "EXTERNAL"
  val all: Set[String] = Set(COURSE, ASSESSMENT, LEARNING_PATH, EXTERNAL)
}

/**
 * One held skill, computed from the ledger by `AttainmentRules.project` and never stored. Every
 * field is read off the governing row - the earliest live evidence row for the skill.
 *
 * There is no status field: held is the only state, and not held is the absence of an entry.
 */
case class SkillEntry(skillId: String,
                      frameworkId: String,
                      sourceType: String,
                      governingEvidenceId: String,
                      attainedOn: Long)

/** One row of a learner's gap against a role. */
case class GapRow(skillId: String, status: String)

/** A course or Learning Path that teaches at least one skill, as the search service returns it. */
case class Candidate(id: String, name: String, primaryCategory: String, skills: Set[String])

/**
 * A candidate scored against one learner's gap.
 *
 * `alreadyHeld` is the effort proxy: skills the candidate teaches that the learner already holds
 * are the part they would sit through for nothing, or that waiving would skip.
 */
case class RankedCandidate(candidate: Candidate,
                           gapCovered: Int,
                           alreadyHeld: Int,
                           totalSkills: Int)

/** One row of an LP's coverage report against its target role. */
case class CoverageRow(skillId: String, taughtBy: List[String], status: String)

/**
 * What a programme delivers against what its target role needs.
 *
 * `unassessed` names the skills the programme teaches but no question in it measures; each can
 * only ever be completion-derived.
 */
case class CoverageReport(collectionId: String,
                          frameworkId: String,
                          roleId: String,
                          courses: Int,
                          rows: List[CoverageRow],
                          unassessed: List[String],
                          taught: Set[String])

/** Learner's current and target roles. */
case class RoleAssignment(userId: String,
                          frameworkId: String,
                          currentRole: Option[String],
                          targetRoles: Set[String],
                          source: String,
                          assignedOn: Long)

object RoleSource {
  val HRMS = "HRMS"
  val PROFILE = "PROFILE"
  val SELF = "SELF"
}

/** Every authored role of a framework with the skills it requires, RETIRED included. */
case class RoleIndex(skills: Map[String, Set[String]], retired: Set[String]) {
  def live: Set[String] = skills.keySet -- retired
}

/** One authored requirement row: role X requires leaf skill Y, in framework Z. */
case class RoleSkillRow(frameworkId: String, roleId: String, skillId: String,
                        roleName: String, status: String, version: Int, addedOn: Long,
                        updatedOn: Long = 0L)

/** A role as authored: its identity plus the full set of leaf skills it requires. */
case class RoleDefinition(roleId: String, name: String, skills: Set[String],
                          status: String = RoleStatus.LIVE, version: Int = 1, updatedOn: Long = 0L)

/**
 * What an upsert or import changed for one role.
 *
 * `rejected` is the requirements dropped because they do not name a leaf. They are reported rather
 * than silently ignored: an author who mistypes a code, or points a role at an interior term, needs
 * to see it at write time - the alternative is a role that quietly requires less than intended.
 */
case class RoleDiff(roleId: String, added: Set[String], removed: Set[String],
                    unchanged: Set[String], rejected: Set[String], retired: Boolean = false) {
  def changed: Boolean = added.nonEmpty || removed.nonEmpty || retired
}

/**
 * Lifecycle of a role definition in `role_skill`.
 *
 * Roles are RETIRED, never deleted, for the same reason terms are: evidence and enrolments point at
 * them, and `user_role.assigned_role` / a collection's `targetRole` hold the code with no foreign
 * key behind it. A retired role stops being offerable as a target but still resolves for anyone
 * already holding it.
 */
object RoleStatus {
  val LIVE = "LIVE"
  val RETIRED = "RETIRED"
}

/** One recorded change to a learner's user_role row. */
case class RoleAssignmentChange(userId: String, changeId: String, frameworkId: String,
                                assignedRole: Option[String], targetRoles: Set[String], source: String,
                                changedBy: Option[String], changedOn: Long)
