package org.sunbird.viewer.competency

import org.sunbird.assessment.service.CassandraService
import org.sunbird.cassandra.CassandraOperation
import org.sunbird.logging.LoggerUtil
import org.sunbird.request.RequestContext
import org.sunbird.viewer.util.LpPolicyUtil

/**
 * One entry point for everything skill-related, so call sites stay a line long.
 * Composes the framework resolver, the ledger and the projector.
 */
class CompetencyService(cassandra: CassandraOperation, keyspace: String,
                        lpPolicyUtil: LpPolicyUtil = LpPolicyUtil()) {

  private val logger = new LoggerUtil(classOf[CompetencyService])

  // Factories rather than inline construction so a test can supply an in-memory DAO and a canned
  // framework. Called from the constructor: an override must not read the subclass's own fields.
  protected def newDao(): CompetencyDao = new CompetencyDao(cassandra, keyspace)
  protected def newFrameworkUtil(dao: CompetencyDao): CompetencyFrameworkUtil =
    CompetencyFrameworkUtil(dao.readRoleSkills)

  private[competency] val dao = newDao()
  private[competency] val frameworkUtil = newFrameworkUtil(dao)
  private[competency] val ledger =
    new CompetencyLedger(dao, frameworkUtil, new CassandraService(Some(cassandra)))
  private[competency] val projector = new CompetencyProjector(dao, ledger, frameworkUtil)

  /** The framework a collection declares, if any. */
  def frameworkOf(collectionId: String, ctx: RequestContext): Option[String] =
    frameworkUtil.frameworkOf(collectionId, ctx)

  def meta(frameworkId: String, ctx: RequestContext): CompetencyMeta =
    frameworkUtil.meta(frameworkId, ctx)

  /** `meta` plus the roles, read fresh. For the paths that answer questions about roles. */
  def metaWithRoles(frameworkId: String, ctx: RequestContext): CompetencyMeta =
    frameworkUtil.withRoles(frameworkId, ctx)

  /** node id -> the leaf skills it teaches, for the waiver test. */
  def claimsOf(nodeIds: List[String], m: CompetencyMeta,
               ctx: RequestContext): Map[String, List[String]] =
    if (m.isEmpty) Map.empty else frameworkUtil.leafClaimsOf(nodeIds, m, ctx)

  // ---- write path -----------------------------------------------------------------------------

  /** A trackable node completed. Records the skills it teaches; badges follow. */
  def onNodeCompleted(userId: String, frameworkId: String, nodeId: String, batchId: String,
                      isRoot: Boolean, completedOn: Long, ctx: RequestContext): Unit = {
    val m = meta(frameworkId, ctx)
    if (m.isEmpty) return
    projector.recording(userId, ctx) { snap =>
      if (isRoot) ledger.creditCollection(snap, m, nodeId, batchId, completedOn, ctx)
      else ledger.creditCourse(snap, m, nodeId, batchId, completedOn, ctx)
    }
  }

  /** An assessment was scored. Records every skill answered at full marks; badges follow. */
  def onAssessed(userId: String, frameworkId: String, collectionId: String, batchId: String,
                 questionSetIds: List[String], ctx: RequestContext): Unit = {
    val m = meta(frameworkId, ctx)
    if (m.isEmpty || questionSetIds.isEmpty) return
    projector.recording(userId, ctx) { snap =>
      ledger.creditAssessments(snap, m, collectionId, batchId, questionSetIds, ctx)
    }
  }

  def importExternal(userId: String, frameworkId: String, skillId: String, sourceId: String,
                     issuerId: Option[String], note: Option[String], occurredOn: Long,
                     ctx: RequestContext): Boolean = {
    val m = meta(frameworkId, ctx)
    if (m.isEmpty) return false
    projector.recording(userId, ctx) { snap =>
      ledger.importExternal(snap, m, skillId, sourceId, issuerId, note, occurredOn, ctx).toSet
    }.touched.nonEmpty
  }

  def revokeEvidence(userId: String, skillId: String, evidenceId: String, reason: String,
                     ctx: RequestContext): Unit = {
    projector.recording(userId, ctx) { snap =>
      ledger.revoke(snap, skillId, evidenceId, reason, ctx)
      Set(skillId)
    }
  }

  // ---- read path ------------------------------------------------------------------------------

  /** Held skills, sorted by skill id, computed from the ledger. */
  def profile(userId: String, ctx: RequestContext): List[SkillEntry] =
    projector.held(userId, ctx).values.toList.sortBy(_.skillId)

  /**
   * Held skills with every evidence row behind each, revoked included, newest first. One read of
   * the learner's ledger partition serves both.
   */
  def profileWithEvidence(userId: String, ctx: RequestContext): List[(SkillEntry, List[Evidence])] = {
    val bySkill = dao.evidenceOfUser(userId, ctx).groupBy(_.skillId)
    bySkill.toList.flatMap { case (_, rows) =>
      AttainmentRules.project(rows).map(_ -> rows.sortBy(_.evidenceId)(Ordering[String].reverse))
    }.sortBy(_._1.skillId)
  }

  /** Everything the learner currently holds. The waiver test and the gap both read this. */
  def heldSkills(userId: String, ctx: RequestContext): Set[String] =
    projector.held(userId, ctx).keySet

  // skills an LP batch's own assessments proved; Adaptive waives on these, never on prior learning
  def assessedSkills(userId: String, batchId: String, questionSetIds: List[String], ctx: RequestContext): Set[String] =
    if (questionSetIds.isEmpty) Set.empty
    else AttainmentRules.live(dao.evidenceOfUser(userId, ctx))
      .filter(e => e.sourceType == SourceType.ASSESSMENT && e.batchId == batchId && questionSetIds.contains(e.sourceId))
      .map(_.skillId).toSet

  def role(userId: String, ctx: RequestContext): Option[RoleAssignment] =
    dao.roleOf(userId, ctx)

  /**
   * Writes a learner's current and target roles.
   *
   * Every role the assignment INTRODUCES must be live in the framework; an unknown code would be
   * measured against nothing. A role the learner already holds is kept even if it has since been
   * retired, so changing only the targets never fails on the current role.
   */
  def updateRole(a: RoleAssignment, ctx: RequestContext, changedBy: Option[String] = None): Unit = {
    val existing = dao.roleOf(a.userId, ctx)
    val held = existing.filter(_.frameworkId == a.frameworkId)
      .map(e => e.currentRole.toSet ++ e.targetRoles).getOrElse(Set.empty)
    requireLive(a.frameworkId, a.currentRole.toSet ++ a.targetRoles -- held, ctx)
    dao.upsertRole(a, ctx)
    recordAssignment(existing, a, changedBy, ctx)
    logger.info(ctx, s"competency.role: set | user=${a.userId} current=${a.currentRole.getOrElse("-")} " +
      s"targets=[${a.targetRoles.mkString(",")}] source=${a.source}")
  }

  /**
   * Assigns a learner's CURRENT role - an organisational fact, not a preference.
   *
   * Distinct from `updateRole`, which the learner drives for their own target. The current role is
   * what someone is accountable for today, so letting a learner set it would make readiness
   * unreportable: an org cannot say "42% of our ICU nurses are ready" if nurses self-declare.
   * Hence an admin path, stamped HRMS, with the learner's own `targetRoles` preserved untouched.
   *
   * The role must be live in the framework: an unknown one would leave a learner measured against
   * requirements nobody authored.
   */
  def assignRole(userId: String, frameworkId: String, role: String,
                 ctx: RequestContext, changedBy: Option[String] = None): RoleAssignment = {
    requireLive(frameworkId, Set(role), ctx)

    val existing = dao.roleOf(userId, ctx)
    val next = RoleAssignment(
      userId = userId,
      frameworkId = frameworkId,
      currentRole = Some(role),
      // The learner's aspiration is theirs; an assignment must not silently clear it.
      targetRoles = existing.map(_.targetRoles).getOrElse(Set.empty),
      source = RoleSource.HRMS,
      assignedOn = System.currentTimeMillis())
    dao.upsertRole(next, ctx)
    recordAssignment(existing, next, changedBy, ctx)
    logger.info(ctx, s"competency.role: assigned | user=$userId framework=$frameworkId role=$role")
    next
  }

  /**
   * Rejects any role not live in the framework. Reads the table, not the cached framework, so a
   * role authored a moment ago is assignable at once.
   */
  private def requireLive(frameworkId: String, roles: Set[String], ctx: RequestContext): Unit =
    if (roles.nonEmpty) {
      val live = dao.readRoleSkills(frameworkId, ctx).live
      val unknown = roles -- live
      if (unknown.nonEmpty)
        throw new IllegalArgumentException(
          s"No such live role in $frameworkId: ${unknown.toList.sorted.mkString(", ")}. " +
            s"Live roles: ${live.toList.sorted.mkString(", ")}")
    }

  // a history write never fails the change it records
  private def recordAssignment(before: Option[RoleAssignment], a: RoleAssignment, changedBy: Option[String],
                               ctx: RequestContext): Unit = {
    val unchanged = before.exists(e => e.frameworkId == a.frameworkId && e.currentRole == a.currentRole &&
      e.targetRoles == a.targetRoles && e.source == a.source)
    if (!unchanged) {
      val at = CompetencyDao.nextChangeTime()
      try dao.insertRoleAssignmentChange(RoleAssignmentChange(a.userId, CompetencyDao.changeId(at), a.frameworkId,
        a.currentRole, a.targetRoles, a.source, changedBy, at), ctx)
      catch {
        case e: Exception => logger.error(ctx, s"competency.role: history write failed | user=${a.userId}", e)
      }
    }
  }

  /** A learner's role changes, newest first. */
  def roleAssignmentHistory(userId: String, ctx: RequestContext): List[RoleAssignmentChange] =
    dao.roleAssignmentHistory(userId, ctx)

  /**
   * Gap against one role, RETIRED roles included. None when the role cannot be measured - it does
   * not exist, or requires nothing - so the caller never reports such a role as 100% ready.
   */
  def gap(userId: String, frameworkId: String, roleId: String,
          ctx: RequestContext): Option[(List[GapRow], Int)] =
    frameworkUtil.requirements(frameworkId, roleId, ctx).map { required =>
      val rows = GapCalculator.rows(required, heldSkills(userId, ctx))
      (rows, GapCalculator.readiness(rows))
    }

  /**
   * The skills a programme attests for one learner: what its courses teach, intersected with what
   * the learner actually holds.
   *
   * Not the programme's whole claim. A learner who was waived out of a course still holds its
   * skills and so is attested for them; a learner who finished a course whose skills were later
   * revoked is not.
   */
  def attestedSkills(userId: String, frameworkId: String, courses: List[String],
                     ctx: RequestContext): List[String] = {
    val m = meta(frameworkId, ctx)
    if (m.isEmpty || courses.isEmpty) return Nil
    val taught = claimsOf(courses, m, ctx).values.flatten.toSet
    taught.intersect(heldSkills(userId, ctx)).toList.sorted
  }

  /** Required skill set per role for the whole framework. */
  def allRequirements(frameworkId: String, ctx: RequestContext): Map[String, Set[String]] =
    frameworkUtil.allRequirements(frameworkId, ctx)

  /** Skills still outstanding for a role. */
  def outstanding(userId: String, frameworkId: String, roleId: String,
                  ctx: RequestContext): List[String] =
    gap(userId, frameworkId, roleId, ctx).map(g => GapCalculator.outstanding(g._1)).getOrElse(Nil)

  /**
   * The gap, plus the courses and paths that close it, best first.
   *
   * The candidate search is skipped when nothing is outstanding, so a learner who already meets
   * the role costs one partition read and no search call.
   */
  def recommend(userId: String, frameworkId: String, roleId: String,
                ctx: RequestContext): (List[String], List[RankedCandidate]) = {
    val missing = outstanding(userId, frameworkId, roleId, ctx).toSet
    if (missing.isEmpty) return (Nil, Nil)
    val ranked = GapCalculator.rankCandidates(
      frameworkUtil.candidatesFor(missing, meta(frameworkId, ctx).skillField, ctx), missing, heldSkills(userId, ctx))
    (missing.toList.sorted, ranked)
  }

  /**
   * Coverage of one programme against its target role.
   *
   * Reports, never blocks: it tells the author which of the role's skills nothing in the path
   * teaches, while that is still cheap to fix. An explicit role overrides the collection's
   * `targetRole`, so an author can check the same path against a second role.
   */
  def coverage(collectionId: String, roleOverride: Option[String],
               ctx: RequestContext): CoverageReport = {
    val lp = lpPolicyUtil.lpMeta(collectionId, ctx)
    val m = metaWithRoles(lp.competencyFramework, ctx)
    val roleId = roleOverride.orElse(frameworkUtil.targetRoleOf(collectionId, ctx)).getOrElse("")
    val courses = lpPolicyUtil.coursesOf(lp)
    val skillsByCourse = claimsOf(courses, m, ctx)
    val taught = skillsByCourse.values.flatten.toSet
    val assessed = claimsOf(lpPolicyUtil.questionsIn(lp), m, ctx).values.flatten.toSet
    val report = CoverageReport(
      collectionId = collectionId,
      frameworkId = lp.competencyFramework,
      roleId = roleId,
      courses = courses.size,
      rows = GapCalculator.coverage(m.skillsOf(roleId), skillsByCourse),
      unassessed = GapCalculator.unassessed(taught, assessed),
      taught = taught)
    logger.info(ctx, s"competency.coverage: $collectionId role=$roleId courses=${courses.size} " +
      s"required=${report.rows.size} notCovered=" +
      s"${report.rows.count(_.status == GapCalculator.NOT_COVERED)} unassessed=${report.unassessed.size}")
    report
  }

  // ---- role authoring -------------------------------------------------------------------------

  /**
   * Leaf codes for a framework, or None when the framework does not resolve.
   *
   * FAILS CLOSED on purpose. A write cannot be validated without the tree, and accepting an
   * unvalidated requirement can mint a role no content is able to satisfy - a failure that only
   * surfaces much later, as a learner stuck short of 100% with no course that closes the gap.
   * Rejecting the write is recoverable; a bad requirement silently in the table is not.
   */
  private def leavesOf(frameworkId: String, ctx: RequestContext): Option[Set[String]] = {
    val m = frameworkUtil.meta(frameworkId, ctx)
    if (m.isEmpty) None else Some(m.leaves)
  }

  /** Roles as authored, RETIRED included, so an admin can see what a learner-facing read hides. */
  def roleRead(frameworkId: String, roleId: Option[String],
               ctx: RequestContext): List[RoleDefinition] =
    dao.roleRowsOf(frameworkId, ctx)
      .filter(r => roleId.forall(_ == r.roleId))
      .groupBy(_.roleId).toList
      .map { case (role, rows) =>
        RoleDefinition(
          roleId = role,
          name = rows.head.roleName,
          skills = rows.map(_.skillId).toSet,
          status = rows.head.status,
          version = rows.map(_.version).max,
          updatedOn = rows.map(_.updatedOn).max)
      }.sortBy(_.roleId)

  /**
   * Replaces one role's requirement set wholesale.
   *
   * REPLACE, NOT MERGE. Upserting only the skills named would make un-ticking a box in the
   * authoring matrix a no-op, so a role could only ever grow and would drift silently from the
   * spreadsheet it was authored in. The caller sends the full set; anything absent is removed.
   *
   * The version counts changes to the requirement set, so an admin can see a role was edited. It is
   * not a pin: earlier requirement sets are not kept.
   *
   * A retired role stays retired: editing its requirements, or re-importing an old matrix that
   * names it, must not quietly offer it to learners again. `reactivate` brings it back.
   *
   * The new rows are written before the removed ones are deleted, each in one batch. If the delete
   * fails, the role briefly requires its old and new skills together until the write is retried;
   * it never requires less than either.
   */
  def roleUpsert(frameworkId: String, role: RoleDefinition, ctx: RequestContext,
                 reactivate: Boolean = false): RoleDiff = {
    val leaves = leavesOf(frameworkId, ctx).getOrElse(
      throw new IllegalArgumentException(
        s"Competency framework did not resolve: $frameworkId. Requirements cannot be validated, " +
          "so the write is rejected rather than stored unchecked."))

    val existing = dao.roleRowsOf(frameworkId, ctx).filter(_.roleId == role.roleId)
    val d = RoleAuthoring.diff(role.roleId, role.skills, existing.map(_.skillId).toSet, leaves)
    requireSkills(frameworkId, List(d))
    val version = RoleAuthoring.nextVersion(
      if (existing.isEmpty) 0 else existing.map(_.version).max, d)
    val name = if (role.name.nonEmpty) role.name else role.roleId
    val retired = existing.exists(_.status == RoleStatus.RETIRED)
    val status = if (retired && !reactivate) RoleStatus.RETIRED else RoleStatus.LIVE

    val addedOn = existing.map(r => r.skillId -> r.addedOn).toMap
    val changed = d.added.nonEmpty || d.removed.nonEmpty || existing.exists(_.roleName != name) ||
      (retired && status == RoleStatus.LIVE)
    // a new role always counts as changed, so existing is non-empty on the else branch
    val updatedOn = if (changed) System.currentTimeMillis() else existing.map(_.updatedOn).max
    // Unchanged rows are rewritten too, so a rename or a reactivation reaches every row of the role.
    dao.writeRoleSkills((d.added ++ d.unchanged).toList.map(sk =>
      RoleSkillRow(frameworkId, role.roleId, sk, name, status, version, addedOn.getOrElse(sk, 0L), updatedOn)), ctx)
    dao.deleteRoleSkills(frameworkId, role.roleId, d.removed, ctx)

    if (d.rejected.nonEmpty)
      logger.info(ctx, s"competency.role: rejected non-leaf requirements | framework=$frameworkId " +
        s"role=${role.roleId} skills=[${d.rejected.toList.sorted.mkString(",")}]")
    invalidate(frameworkId, ctx)
    d
  }

  /**
   * Retires a role: it stops being offerable as a target but still resolves for anyone holding it.
   *
   * Not a delete. `user_role.assigned_role`, a collection's `targetRole` and this table all carry
   * the role code with no foreign key behind them, so deleting would orphan learner assignments and
   * leave learning paths pointing at nothing.
   */
  def roleRetire(frameworkId: String, roleId: String, ctx: RequestContext): RoleDiff = {
    val rows = dao.roleRowsOf(frameworkId, ctx).filter(_.roleId == roleId)
    val now = System.currentTimeMillis()
    val firstRetire = rows.exists(_.status != RoleStatus.RETIRED)
    dao.writeRoleSkills(rows.map(r =>
      r.copy(status = RoleStatus.RETIRED, updatedOn = if (firstRetire) now else r.updatedOn)), ctx)
    invalidate(frameworkId, ctx)
    RoleDiff(roleId, Set.empty, Set.empty, rows.map(_.skillId).toSet, Set.empty, retired = rows.nonEmpty)
  }

  /**
   * Applies a whole authoring matrix, reporting what changed.
   *
   * `dryRun` is the `plan` half of the spec engine's validate -> plan -> apply: moving the map out
   * of the framework lost that diff, and a blind upsert cannot express a removal.
   *
   * A role present in the table but absent from the matrix is NOT touched. An import is a statement
   * about the roles it names, not a declaration that no others exist - a partial spreadsheet must
   * not retire half the framework. Removing a role is the explicit retire call.
   */
  def roleImport(frameworkId: String, roles: List[RoleDefinition], dryRun: Boolean,
                 ctx: RequestContext): List[RoleDiff] = {
    val leaves = leavesOf(frameworkId, ctx).getOrElse(
      throw new IllegalArgumentException(
        s"Competency framework did not resolve: $frameworkId. Nothing was imported."))
    val existing = dao.roleRowsOf(frameworkId, ctx).groupBy(_.roleId)

    val diffs = roles.map(role => RoleAuthoring.diff(role.roleId, role.skills,
      existing.getOrElse(role.roleId, Nil).map(_.skillId).toSet, leaves))
    // Checked across the whole matrix first, so one bad row writes nothing rather than half - and
    // before the dry-run branch, so a dry run refuses exactly what the real run would.
    requireSkills(frameworkId, diffs)
    if (dryRun) diffs
    else roles.map(roleUpsert(frameworkId, _, ctx))
  }

  /**
   * Rejects a role left with no valid leaf skill. Applying it would delete every row of the role -
   * a role exists only as rows - so a typo or a missing `skills` key would silently remove it.
   * Retiring is the explicit way to stop using a role.
   */
  private def requireSkills(frameworkId: String, diffs: List[RoleDiff]): Unit = {
    val empty = diffs.filter(d => (d.added ++ d.unchanged).isEmpty)
    if (empty.nonEmpty)
      throw new IllegalArgumentException(
        s"Roles with no valid leaf skill of $frameworkId: " +
          empty.map(d => s"${d.roleId} (rejected: ${d.rejected.toList.sorted.mkString(", ")})").mkString("; ") +
          ". Nothing was written. To stop using a role, retire it.")
  }

  // ---- admin ----------------------------------------------------------------------------------

  def reproject(userId: String, ctx: RequestContext): Int = projector.reproject(userId, ctx)

  /** Drops the framework cache so a freshly published framework is picked up at once. */
  def invalidate(frameworkId: String, ctx: RequestContext): Unit = {
    CompetencyFrameworkUtil.invalidate(frameworkId)
    logger.info(ctx, s"competency.cache: invalidated | framework=" +
      s"${if (frameworkId == null || frameworkId.isEmpty) "ALL" else frameworkId}")
  }
}

object CompetencyService {
  def apply(cassandra: CassandraOperation, keyspace: String): CompetencyService =
    new CompetencyService(cassandra, keyspace)
}
