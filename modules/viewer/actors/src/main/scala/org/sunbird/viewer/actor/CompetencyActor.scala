package org.sunbird.viewer.actor

import org.sunbird.cassandra.CassandraOperation
import org.sunbird.enrolments.BaseEnrolmentActor
import org.sunbird.exception.ProjectCommonException
import org.sunbird.helper.ServiceFactory
import org.sunbird.keys.JsonKey
import org.sunbird.learner.util.Util
import org.sunbird.request.{Request, RequestContext}
import org.sunbird.response.{Response, ResponseCode}
import org.sunbird.viewer.competency.{CompetencyService, CoverageRow, GapCalculator, GapRow,
  RankedCandidate, RoleAssignment, RoleAssignmentChange, RoleDefinition, RoleDiff, RoleSource, RoleStatus}

import java.util
import scala.collection.JavaConverters._

/** Read and write APIs for the skill profile, the gap against a role, and the evidence ledger. */
class CompetencyActor extends BaseEnrolmentActor {

  private var cassandraOperation: CassandraOperation = ServiceFactory.getInstance
  private val enrolmentDBInfo = Util.dbInfoMap.get(JsonKey.LEARNER_COURSE_DB)
  private var service: CompetencyService =
    CompetencyService(cassandraOperation, enrolmentDBInfo.getKeySpace)

  /**
   * CompetencyService signals a request it cannot honour - an unknown or retired role, a framework
   * that does not resolve, a role left with no valid skill - with IllegalArgumentException. Anything
   * that is not a ProjectCommonException reaches the client as a 500, so it is translated here into
   * a 400 carrying the service's message.
   */
  override def onReceive(request: Request): Unit =
    try dispatch(request)
    catch {
      case e: IllegalArgumentException => throw new ProjectCommonException(
        ResponseCode.invalidRequestData, e.getMessage, ResponseCode.CLIENT_ERROR.getResponseCode)
    }

  private def dispatch(request: Request): Unit = {
    request.getOperation match {
      case "profileRead"     => profileRead(request)
      case "gapRead"         => gapRead(request)
      case "recommend"       => recommend(request)
      case "coverageRead"    => coverageRead(request)
      case "roleUpdate"      => roleUpdate(request)
      case "evidenceImport"  => evidenceImport(request)
      case "evidenceRevoke"  => evidenceRevoke(request)
      case "roleList"        => roleList(request)
      case "roleDefRead"     => roleDefRead(request)
      case "roleUpsert"      => roleUpsert(request)
      case "roleRetire"      => roleRetire(request)
      case "roleImport"      => roleImport(request)
      case "roleAssign"      => roleAssign(request)
      case "reproject"       => reproject(request)
      case "cacheInvalidate" => cacheInvalidate(request)
      case "roleHistoryRead"     => roleHistoryRead(request)
      case "userRoleHistoryRead" => userRoleHistoryRead(request)
      case _                 => onReceiveUnsupportedOperation(request.getOperation)
    }
  }

  private def userId(request: Request): String = request.get(JsonKey.USER_ID).asInstanceOf[String]

  private def str(request: Request, key: String): Option[String] =
    Option(request.get(key)).map(_.toString).map(_.trim).filter(_.nonEmpty)

  private def require(request: Request, key: String): String =
    str(request, key).getOrElse(throw new ProjectCommonException(
      ResponseCode.mandatoryParamsMissing,
      s"Missing mandatory parameter: $key",
      ResponseCode.CLIENT_ERROR.getResponseCode))

  private def reply(payload: (String, AnyRef)*): Unit = {
    val response = new Response
    payload.foreach { case (k, v) => response.put(k, v) }
    sender().tell(response, self)
  }

  /** The learner's held skills, optionally with the supporting evidence expanded. */
  private def profileRead(request: Request): Unit = {
    val ctx = request.getRequestContext
    val uid = userId(request)
    val withEvidence = Option(request.get("evidence")).exists(v => "true".equalsIgnoreCase(v.toString))
    val held =
      if (withEvidence) service.profileWithEvidence(uid, ctx)
      else service.profile(uid, ctx).map(_ -> Nil)
    val entries = held.map { case (e, evidence) =>
      val m = new util.HashMap[String, AnyRef]()
      m.put("skillId", e.skillId)
      m.put("frameworkId", e.frameworkId)
      m.put("sourceType", e.sourceType)
      m.put("attainedOn", new util.Date(e.attainedOn))
      if (withEvidence) m.put("evidence", evidence.map { ev =>
        val em = new util.HashMap[String, AnyRef]()
        em.put("evidenceId", ev.evidenceId)
        em.put("sourceType", ev.sourceType)
        em.put("sourceId", ev.sourceId)
        ev.score.foreach(v => em.put("score", java.lang.Double.valueOf(v)))
        ev.maxScore.foreach(v => em.put("maxScore", java.lang.Double.valueOf(v)))
        ev.issuerId.foreach(v => em.put("issuerId", v))
        em.put("occurredOn", new util.Date(ev.occurredOn))
        em.put("revoked", java.lang.Boolean.valueOf(ev.revoked))
        ev.revokedReason.foreach(v => em.put("revokedReason", v))
        em
      }.asJava)
      m
    }.asJava
    logger.info(ctx, s"competency.api: profileRead | user=$uid held=${entries.size}")
    reply("skills" -> entries, "count" -> Integer.valueOf(entries.size))
  }

  /**
   * Gap against the learner's current role and each target role.
   *
   * Both are returned rather than one: the current role says whether the learner is doing the job
   * they hold, the target says how far the next one is, and a client showing only one of those has
   * to guess which the learner wanted.
   */
  private def gapRead(request: Request): Unit = {
    val ctx = request.getRequestContext
    val uid = userId(request)
    val rows = service.roles(uid, ctx)
    val requested = str(request, "frameworkId")
    val explicit = str(request, "role")
    // with frameworkId only that framework is measured; without it, every framework the learner has roles in
    val scope = requested.map(f => rows.filter(_.frameworkId == f)).getOrElse(rows)
    val currentRow = scope.find(_.currentRole.isDefined)
    val frameworkId = requested.orElse(currentRow.map(_.frameworkId)).orElse(rows.headOption.map(_.frameworkId)).getOrElse("")

    if (frameworkId.isEmpty) {
      logger.info(ctx, s"competency.api: gapRead no framework | user=$uid")
      reply("frameworkId" -> "", "current" -> null, "targets" -> new util.ArrayList[AnyRef]())
      return
    }
    val current: Option[(String, String)] = explicit.map(frameworkId -> _)
      .orElse(currentRow.flatMap(r => r.currentRole.map(r.frameworkId -> _)))
    val targets: List[(String, String)] =
      if (explicit.isDefined) Nil
      else scope.sortBy(_.frameworkId).flatMap(r => r.targetRoles.toList.sorted.map(r.frameworkId -> _))

    logger.info(ctx, s"competency.api: gapRead | user=$uid current=${current.map(_._2).getOrElse("-")} " +
      s"targets=[${targets.map { case (f, r) => s"$f:$r" }.mkString(",")}]")
    reply(
      "frameworkId" -> frameworkId,
      "current" -> current.map { case (f, r) => roleGap(uid, f, r, ctx) }.orNull,
      "targets" -> targets.map { case (f, r) => roleGap(uid, f, r, ctx) }.asJava)
  }

  private def roleGap(uid: String, frameworkId: String, roleId: String,
                      ctx: RequestContext): util.Map[String, AnyRef] = {
    val m = new util.HashMap[String, AnyRef]()
    m.put("role", roleId)
    m.put("frameworkId", frameworkId)
    val measured = service.gap(uid, frameworkId, roleId, ctx)
    // A role that does not resolve gets no readiness at all, never a 100 the client would show.
    m.put("resolved", java.lang.Boolean.valueOf(measured.isDefined))
    val (rows, readiness) = measured.getOrElse((Nil, -1))
    m.put("readiness", if (measured.isDefined) Integer.valueOf(readiness) else null)
    m.put("required", Integer.valueOf(rows.size))
    m.put("met", Integer.valueOf(rows.count(_.status == GapCalculator.MET)))
    m.put("gap", rows.map(gapRow).asJava)
    m.put("outstanding", GapCalculator.outstanding(rows).asJava)
    m
  }

  private def gapRow(r: GapRow): util.Map[String, AnyRef] = {
    val m = new util.HashMap[String, AnyRef]()
    m.put("skillId", r.skillId)
    m.put("status", r.status)
    m
  }

  /**
   * The outstanding skills, plus the courses and paths that close them, best first.
   *
   * A target role is preferred over the current one here, unlike gapRead: a learner asking what to
   * do next is asking about where they are going, not where they already are.
   */
  private def recommend(request: Request): Unit = {
    val ctx = request.getRequestContext
    val uid = userId(request)
    val rows = service.roles(uid, ctx)
    val requested = str(request, "frameworkId")
    val scope = requested.map(f => rows.filter(_.frameworkId == f)).getOrElse(rows)
    val currentFw = rows.find(_.currentRole.isDefined).map(_.frameworkId)
    // a target in the current role's framework first, then any target, then the current role
    val picked: Option[(String, String)] = str(request, "role") match {
      case Some(r) => requested.orElse(currentFw).orElse(rows.headOption.map(_.frameworkId)).map(_ -> r)
      case None =>
        scope.sortBy(r => (!currentFw.contains(r.frameworkId), r.frameworkId))
          .flatMap(r => r.targetRoles.toList.sorted.map(r.frameworkId -> _)).headOption
          .orElse(scope.find(_.currentRole.isDefined).flatMap(r => r.currentRole.map(r.frameworkId -> _)))
    }
    val (frameworkId, roleId) = picked.getOrElse(("", ""))
    if (frameworkId.isEmpty || roleId.isEmpty) {
      reply("skills" -> new util.ArrayList[AnyRef](), "candidates" -> new util.ArrayList[AnyRef](),
        "role" -> "")
      return
    }
    val (codes, ranked) = service.recommend(uid, frameworkId, roleId, ctx)
    logger.info(ctx, s"competency.api: recommend | user=$uid framework=$frameworkId role=$roleId " +
      s"outstanding=${codes.size} candidates=${ranked.size}")
    reply("skills" -> codes.asJava, "candidates" -> ranked.map(candidate).asJava,
      "role" -> roleId, "frameworkId" -> frameworkId)
  }

  private def candidate(r: RankedCandidate): util.Map[String, AnyRef] = {
    val m = new util.HashMap[String, AnyRef]()
    m.put("identifier", r.candidate.id)
    m.put("name", r.candidate.name)
    m.put("primaryCategory", r.candidate.primaryCategory)
    m.put("skills", r.candidate.skills.toList.sorted.asJava)
    m.put("gapCovered", Integer.valueOf(r.gapCovered))
    m.put("alreadyHeld", Integer.valueOf(r.alreadyHeld))
    m.put("totalSkills", Integer.valueOf(r.totalSkills))
    m
  }

  /**
   * Coverage of a programme against its target role. Authoring-time, not learner-facing.
   *
   * Reports and never blocks, so a path with an uncovered skill still publishes; the author simply
   * learns which one before any learner enrols.
   */
  private def coverageRead(request: Request): Unit = {
    val ctx = request.getRequestContext
    val collectionId = require(request, "collectionId")
    val report = service.coverage(collectionId, str(request, "role"), ctx)
    val notCovered = report.rows.filter(_.status == GapCalculator.NOT_COVERED).map(_.skillId)
    reply(
      "collectionId" -> report.collectionId,
      "frameworkId" -> report.frameworkId,
      "role" -> report.roleId,
      "courses" -> Integer.valueOf(report.courses),
      "required" -> Integer.valueOf(report.rows.size),
      "covered" -> Integer.valueOf(report.rows.size - notCovered.size),
      "coverage" -> report.rows.map(coverageRow).asJava,
      "notCovered" -> notCovered.asJava,
      "taught" -> report.taught.toList.sorted.asJava,
      "unassessed" -> report.unassessed.asJava)
  }

  private def coverageRow(r: CoverageRow): util.Map[String, AnyRef] = {
    val m = new util.HashMap[String, AnyRef]()
    m.put("skillId", r.skillId)
    m.put("status", r.status)
    m.put("taughtBy", r.taughtBy.asJava)
    m
  }

  private def roleUpdate(request: Request): Unit = {
    val ctx = request.getRequestContext
    val uid = userId(request)
    val rows = service.roles(uid, ctx)
    // without frameworkId: the current role's framework, else the learner's only framework
    val frameworkId = str(request, "frameworkId")
      .orElse(rows.find(_.currentRole.isDefined).map(_.frameworkId))
      .orElse(if (rows.size == 1) Some(rows.head.frameworkId) else None)
      .getOrElse(throw new ProjectCommonException(
        ResponseCode.mandatoryParamsMissing,
        "Missing mandatory parameter: frameworkId",
        ResponseCode.CLIENT_ERROR.getResponseCode))
    val targets = Option(request.get("targetRoles")).collect {
      case l: util.List[_] => l.asScala.map(_.toString).filter(_.nonEmpty).toSet
    }.getOrElse(rows.find(_.frameworkId == frameworkId).map(_.targetRoles).getOrElse(Set.empty))
    // only the privileged HRMS route can send currentRole; the learner route drops it
    service.updateRole(RoleAssignment(uid, frameworkId, str(request, "currentRole"), targets,
      str(request, "source").getOrElse(RoleSource.SELF), System.currentTimeMillis()), ctx, str(request, "changedBy"))
    reply("status" -> "SUCCESS")
  }

  private def evidenceImport(request: Request): Unit = {
    val ctx = request.getRequestContext
    val uid = require(request, "importUserId")
    val frameworkId = require(request, "frameworkId")
    val skillId = require(request, "skillId")
    val sourceId = str(request, "sourceId").getOrElse("external")
    val occurredOn = Option(request.get("occurredOn")).collect { case n: Number => n.longValue() }
      .getOrElse(System.currentTimeMillis())
    val ok = service.importExternal(uid, frameworkId, skillId, sourceId,
      str(request, "issuerId"), occurredOn, ctx)
    if (!ok) throw new ProjectCommonException(
      ResponseCode.invalidRequestData,
      s"Unresolvable framework, or $skillId is not a leaf skill of it: framework=$frameworkId",
      ResponseCode.CLIENT_ERROR.getResponseCode)
    reply("status" -> "SUCCESS")
  }

  private def evidenceRevoke(request: Request): Unit = {
    val ctx = request.getRequestContext
    service.revokeEvidence(
      require(request, "revokeUserId"), require(request, "skillId"),
      require(request, "evidenceId"), str(request, "reason").getOrElse("unspecified"), ctx)
    reply("status" -> "SUCCESS")
  }

  /** Live roles and all role names, from `role_skill` alone; no roles means 404. */
  private def roleList(request: Request): Unit = {
    val ctx = request.getRequestContext
    val frameworkId = require(request, "frameworkId")
    val defs = service.roleRead(frameworkId, None, ctx)
    if (defs.isEmpty) throw new ProjectCommonException(
      ResponseCode.resourceNotFound,
      s"No roles are defined for competency framework $frameworkId, or the framework does not exist.",
      ResponseCode.RESOURCE_NOT_FOUND.getResponseCode)
    val roles: util.Map[String, util.List[String]] =
      defs.filter(_.status == RoleStatus.LIVE)
        .map(r => r.roleId -> r.skills.toList.sorted.asJava).toMap.asJava
    reply(
      "frameworkId" -> frameworkId,
      "roles" -> roles,
      // Codes are not display strings: without these the client de-slugs "staff-nurse-icu" into
      // "Staff nurse icu", losing the authored capitalisation and punctuation.
      "roleNames" -> defs.map(r => r.roleId -> r.name).toMap.asJava)
  }

  // ---- role authoring -------------------------------------------------------------------------
  //
  // The role -> skill map lives in `role_skill`, not in the framework, so lern owns these writes.
  // They are ordinary authenticated routes, deliberately NOT under /private: any path containing
  // "private" skips token validation in LernServiceRequestInterceptor, and these requirements are
  // the input to every learner's readiness. CompetencyController restricts them to org and system
  // admins, from the user token.

  private def strings(request: Request, key: String): Set[String] =
    Option(request.get(key)).collect {
      case l: util.List[_] => l.asScala.map(_.toString.trim).filter(_.nonEmpty).toSet
    }.getOrElse(Set.empty)

  private def roleDef(m: util.Map[String, AnyRef]): RoleDefinition = {
    val code = Option(m.get("roleId")).map(_.toString.trim).filter(_.nonEmpty).getOrElse(
      throw new ProjectCommonException(
        ResponseCode.mandatoryParamsMissing,
        "Every entry in `roles` needs a roleId",
        ResponseCode.CLIENT_ERROR.getResponseCode))
    val skills = Option(m.get("skills")).collect {
      case l: util.List[_] => l.asScala.map(_.toString.trim).filter(_.nonEmpty).toSet
    }.getOrElse(Set.empty)
    RoleDefinition(code, Option(m.get("name")).map(_.toString).getOrElse(code), skills)
  }

  private def diffRow(d: RoleDiff): util.Map[String, AnyRef] = {
    val m = new util.HashMap[String, AnyRef]()
    m.put("roleId", d.roleId)
    m.put("added", d.added.toList.sorted.asJava)
    m.put("removed", d.removed.toList.sorted.asJava)
    m.put("unchanged", d.unchanged.toList.sorted.asJava)
    m.put("rejected", d.rejected.toList.sorted.asJava)
    m.put("changed", java.lang.Boolean.valueOf(d.changed))
    if (d.retired) m.put("retired", java.lang.Boolean.TRUE)
    m
  }

  private def roleRow(r: RoleDefinition): util.Map[String, AnyRef] = {
    val m = new util.HashMap[String, AnyRef]()
    m.put("roleId", r.roleId)
    m.put("name", r.name)
    m.put("skills", r.skills.toList.sorted.asJava)
    m.put("skillCount", Integer.valueOf(r.skills.size))
    m.put("status", r.status)
    m.put("version", Integer.valueOf(r.version))
    m.put("updatedOn", if (r.updatedOn > 0) new util.Date(r.updatedOn) else null)
    m
  }

  /**
   * Admin assigns a learner's CURRENT role.
   *
   * The target user comes from an explicit `assignUserId` body key, NOT from the token: this is the
   * one competency write that acts on somebody else. CompetencyController restricts it to admins,
   * as with the other role-authoring endpoints.
   */
  private def roleAssign(request: Request): Unit = {
    val ctx = request.getRequestContext
    val frameworkId = require(request, "frameworkId")
    val target = require(request, "assignUserId")
    val role = require(request, "role")
    val a = service.assignRole(target, frameworkId, role, ctx, str(request, "changedBy"))
    logger.info(ctx, s"competency.api: roleAssign | user=$target role=$role framework=$frameworkId")
    reply("userId" -> a.userId,
      "frameworkId" -> a.frameworkId,
      "assignedRole" -> a.currentRole.getOrElse(""),
      "targetRoles" -> a.targetRoles.toList.sorted.asJava,
      "source" -> a.source)
  }

  /** Roles as authored, RETIRED included - distinct from roleList, which serves learners. */
  private def roleDefRead(request: Request): Unit = {
    val ctx = request.getRequestContext
    val frameworkId = require(request, "frameworkId")
    val roles = service.roleRead(frameworkId, str(request, "roleId"), ctx)
    reply("frameworkId" -> frameworkId,
      "roles" -> roles.map(roleRow).asJava,
      "count" -> Integer.valueOf(roles.size))
  }

  private def assignmentRow(c: RoleAssignmentChange): util.Map[String, AnyRef] = {
    val m = new util.HashMap[String, AnyRef]()
    m.put("frameworkId", c.frameworkId)
    m.put("assignedRole", c.assignedRole.orNull)
    m.put("targetRoles", c.targetRoles.toList.sorted.asJava)
    m.put("source", c.source)
    m.put("changedBy", c.changedBy.orNull)
    m.put("changedOn", new util.Date(c.changedOn))
    m
  }

  private def assignmentHistory(uid: String, ctx: RequestContext): Unit = {
    val h = service.roleAssignmentHistory(uid, ctx)
    reply("userId" -> uid, "history" -> h.map(assignmentRow).asJava, "count" -> Integer.valueOf(h.size))
  }

  /** The caller's own role changes, newest first. */
  private def roleHistoryRead(request: Request): Unit =
    assignmentHistory(userId(request), request.getRequestContext)

  /** One learner's role changes, for an admin; the learner is `historyUserId`. */
  private def userRoleHistoryRead(request: Request): Unit =
    assignmentHistory(require(request, "historyUserId"), request.getRequestContext)

  /**
   * Replaces a role's requirement set. `skills` is the FULL set; anything absent is removed.
   * A retired role stays retired unless the request sends `"reactivate": true`.
   */
  private def roleUpsert(request: Request): Unit = {
    val ctx = request.getRequestContext
    val frameworkId = require(request, "frameworkId")
    val roleId = require(request, "roleId")
    val d = service.roleUpsert(frameworkId,
      RoleDefinition(roleId, str(request, "name").getOrElse(roleId), strings(request, "skills")), ctx,
      reactivate = str(request, "reactivate").contains("true"))
    logger.info(ctx, s"competency.role: upsert | framework=$frameworkId role=$roleId " +
      s"added=${d.added.size} removed=${d.removed.size} rejected=${d.rejected.size}")
    reply("frameworkId" -> frameworkId, "diff" -> diffRow(d))
  }

  private def roleRetire(request: Request): Unit = {
    val ctx = request.getRequestContext
    val frameworkId = require(request, "frameworkId")
    val roleId = require(request, "roleId")
    val d = service.roleRetire(frameworkId, roleId, ctx)
    if (!d.retired) throw new ProjectCommonException(
      ResponseCode.resourceNotFound,
      s"No such role in framework $frameworkId: $roleId",
      ResponseCode.RESOURCE_NOT_FOUND.getResponseCode)
    logger.info(ctx, s"competency.role: retired | framework=$frameworkId role=$roleId")
    reply("frameworkId" -> frameworkId, "diff" -> diffRow(d))
  }

  /** The whole authoring matrix. `dryRun: true` reports the diff without writing. */
  private def roleImport(request: Request): Unit = {
    val ctx = request.getRequestContext
    val frameworkId = require(request, "frameworkId")
    val rows = Option(request.get("roles")).collect {
      case l: util.List[_] => l.asScala.toList.collect {
        case m: util.Map[_, _] => roleDef(m.asInstanceOf[util.Map[String, AnyRef]])
      }
    }.getOrElse(Nil)
    if (rows.isEmpty) throw new ProjectCommonException(
      ResponseCode.mandatoryParamsMissing,
      "Missing mandatory parameter: roles",
      ResponseCode.CLIENT_ERROR.getResponseCode)
    val dryRun = Option(request.get("dryRun")).exists(v => v.toString.equalsIgnoreCase("true"))
    val diffs = service.roleImport(frameworkId, rows, dryRun, ctx)
    logger.info(ctx, s"competency.role: import | framework=$frameworkId roles=${rows.size} " +
      s"dryRun=$dryRun changed=${diffs.count(_.changed)}")
    reply("frameworkId" -> frameworkId,
      "dryRun" -> java.lang.Boolean.valueOf(dryRun),
      "roles" -> diffs.map(diffRow).asJava,
      "changed" -> Integer.valueOf(diffs.count(_.changed)))
  }

  /** Re-derives a learner's evidence from their enrolments and attempts; badges follow. */
  private def reproject(request: Request): Unit = {
    val ctx = request.getRequestContext
    val uid = require(request, "reprojectUserId")
    val held = service.reproject(uid, ctx)
    logger.info(ctx, s"competency.api: reproject | user=$uid held=$held")
    reply("status" -> "SUCCESS", "held" -> Integer.valueOf(held))
  }

  private def cacheInvalidate(request: Request): Unit = {
    val ctx = request.getRequestContext
    val frameworkId = str(request, "frameworkId").getOrElse("")
    service.invalidate(frameworkId, ctx)
    reply("status" -> "SUCCESS")
  }

  def configure(ops: CassandraOperation, svc: CompetencyService): CompetencyActor = {
    cassandraOperation = ops; service = svc; this
  }
}
