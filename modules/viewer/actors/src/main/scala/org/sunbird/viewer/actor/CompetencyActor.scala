package org.sunbird.viewer.actor

import org.sunbird.cassandra.CassandraOperation
import org.sunbird.enrolments.BaseEnrolmentActor
import org.sunbird.exception.ProjectCommonException
import org.sunbird.helper.ServiceFactory
import org.sunbird.keys.JsonKey
import org.sunbird.learner.util.Util
import org.sunbird.request.{Request, RequestContext}
import org.sunbird.response.{Response, ResponseCode}
import org.sunbird.viewer.actor.CompetencyParams._
import org.sunbird.viewer.actor.CompetencyResponses._
import org.sunbird.viewer.competency.{CompetencyService, GapCalculator, RoleAssignment, RoleDefinition,
  RoleResolver, RoleSource, RoleStatus}

import java.util
import scala.collection.JavaConverters._

// Skill profile, gap, recommendation, role authoring and evidence ledger APIs.
class CompetencyActor extends BaseEnrolmentActor {

  private var cassandraOperation: CassandraOperation = ServiceFactory.getInstance
  private val enrolmentDBInfo = Util.dbInfoMap.get(JsonKey.LEARNER_COURSE_DB)
  private var service: CompetencyService = CompetencyService(cassandraOperation, enrolmentDBInfo.getKeySpace)

  // the service rejects bad input with IllegalArgumentException, which would otherwise reach the client as a 500
  override def onReceive(request: Request): Unit =
    try dispatch(request)
    catch {
      case e: IllegalArgumentException => throw new ProjectCommonException(
        ResponseCode.invalidRequestData, e.getMessage, ResponseCode.CLIENT_ERROR.getResponseCode)
    }

  private def dispatch(request: Request): Unit = request.getOperation match {
    case "profileRead"         => profileRead(request)
    case "gapRead"             => gapRead(request)
    case "recommend"           => recommend(request)
    case "roleUpdate"          => roleUpdate(request)
    case "roleHistoryRead"     => roleHistoryRead(request)
    case "coverageRead"        => coverageRead(request)
    case "roleList"            => roleList(request)
    case "roleDefRead"         => roleDefRead(request)
    case "roleUpsert"          => roleUpsert(request)
    case "roleRetire"          => roleRetire(request)
    case "roleImport"          => roleImport(request)
    case "roleAssign"          => roleAssign(request)
    case "userRoleHistoryRead" => userRoleHistoryRead(request)
    case "evidenceImport"      => evidenceImport(request)
    case "evidenceRevoke"      => evidenceRevoke(request)
    case "reproject"           => reproject(request)
    case "cacheInvalidate"     => cacheInvalidate(request)
    case _                     => onReceiveUnsupportedOperation(request.getOperation)
  }

  private def profileRead(request: Request): Unit = {
    val ctx = request.getRequestContext
    val uid = userId(request)
    val entries =
      if (flag(request, "evidence")) service.profileWithEvidence(uid, ctx).map { case (e, ev) => skillEntry(e, Some(ev)) }
      else service.profile(uid, ctx).map(skillEntry(_, None))
    logger.info(ctx, s"competency.api: profileRead | user=$uid held=${entries.size}")
    reply("skills" -> entries.asJava, "count" -> Integer.valueOf(entries.size))
  }

  // both the current role and the targets are returned, so the client never has to guess which one the learner meant
  private def gapRead(request: Request): Unit = {
    val ctx = request.getRequestContext
    val uid = userId(request)
    RoleResolver.gapScope(service.roles(uid, ctx), str(request, "frameworkId"), str(request, "role")) match {
      case None =>
        logger.info(ctx, s"competency.api: gapRead no framework | user=$uid")
        reply("frameworkId" -> "", "current" -> null, "targets" -> new util.ArrayList[AnyRef]())
      case Some(scope) =>
        def gapOf(role: (String, String)) = roleGap(role._1, role._2, service.gap(uid, role._1, role._2, ctx))
        logger.info(ctx, s"competency.api: gapRead | user=$uid current=${scope.current.map(_._2).getOrElse("-")} " +
          s"targets=[${scope.targets.map { case (f, r) => s"$f:$r" }.mkString(",")}]")
        reply(
          "frameworkId" -> scope.frameworkId,
          "current" -> scope.current.map(gapOf).orNull,
          "targets" -> scope.targets.map(gapOf).asJava)
    }
  }

  private def recommend(request: Request): Unit = {
    val ctx = request.getRequestContext
    val uid = userId(request)
    RoleResolver.recommendTarget(service.roles(uid, ctx), str(request, "frameworkId"), str(request, "role")) match {
      case None =>
        reply("skills" -> new util.ArrayList[AnyRef](), "candidates" -> new util.ArrayList[AnyRef](), "role" -> "")
      case Some((frameworkId, roleId)) =>
        val (codes, ranked) = service.recommend(uid, frameworkId, roleId, ctx)
        logger.info(ctx, s"competency.api: recommend | user=$uid framework=$frameworkId role=$roleId " +
          s"outstanding=${codes.size} candidates=${ranked.size}")
        reply("skills" -> codes.asJava, "candidates" -> ranked.map(candidate).asJava,
          "role" -> roleId, "frameworkId" -> frameworkId)
    }
  }

  // currentRole and a non-SELF source only arrive from the privileged HRMS route
  private def roleUpdate(request: Request): Unit = {
    val ctx = request.getRequestContext
    val uid = userId(request)
    val rows = service.roles(uid, ctx)
    val frameworkId = RoleResolver.updateFramework(rows, str(request, "frameworkId")).getOrElse(throw missing("frameworkId"))
    val targets = RoleResolver.targetsFor(rows, frameworkId, optStrings(request, "targetRoles"))
    service.updateRole(RoleAssignment(uid, frameworkId, str(request, "currentRole"), targets,
      str(request, "source").getOrElse(RoleSource.SELF), System.currentTimeMillis()), ctx, str(request, "changedBy"))
    reply("status" -> "SUCCESS")
  }

  private def roleHistoryRead(request: Request): Unit =
    assignmentHistory(userId(request), request.getRequestContext)

  // reports and never blocks, so an author learns of an uncovered skill before any learner enrols
  private def coverageRead(request: Request): Unit = {
    val ctx = request.getRequestContext
    val report = service.coverage(require(request, "collectionId"), str(request, "role"), ctx)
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

  private def roleList(request: Request): Unit = {
    val ctx = request.getRequestContext
    val frameworkId = require(request, "frameworkId")
    val defs = service.roleRead(frameworkId, None, ctx)
    if (defs.isEmpty) throw new ProjectCommonException(
      ResponseCode.resourceNotFound,
      s"No roles are defined for competency framework $frameworkId, or the framework does not exist.",
      ResponseCode.RESOURCE_NOT_FOUND.getResponseCode)
    val roles: util.Map[String, util.List[String]] =
      defs.filter(_.status == RoleStatus.LIVE).map(r => r.roleId -> r.skills.toList.sorted.asJava).toMap.asJava
    // display names, so the client does not de-slug codes like "staff-nurse-icu"
    reply("frameworkId" -> frameworkId, "roles" -> roles, "roleNames" -> defs.map(r => r.roleId -> r.name).toMap.asJava)
  }

  private def roleDefRead(request: Request): Unit = {
    val ctx = request.getRequestContext
    val frameworkId = require(request, "frameworkId")
    val roles = service.roleRead(frameworkId, str(request, "roleId"), ctx)
    reply("frameworkId" -> frameworkId, "roles" -> roles.map(roleRow).asJava, "count" -> Integer.valueOf(roles.size))
  }

  private def roleUpsert(request: Request): Unit = {
    val ctx = request.getRequestContext
    val frameworkId = require(request, "frameworkId")
    val roleId = require(request, "roleId")
    val d = service.roleUpsert(frameworkId,
      RoleDefinition(roleId, str(request, "name").getOrElse(roleId), strings(request, "skills")), ctx,
      reactivate = flag(request, "reactivate"))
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

  private def roleImport(request: Request): Unit = {
    val ctx = request.getRequestContext
    val frameworkId = require(request, "frameworkId")
    val rows = Option(request.get("roles")).collect {
      case l: util.List[_] => l.asScala.toList.collect { case m: util.Map[_, _] => roleDef(m.asInstanceOf[util.Map[String, AnyRef]]) }
    }.getOrElse(Nil)
    if (rows.isEmpty) throw missing("roles")
    val dryRun = flag(request, "dryRun")
    val diffs = service.roleImport(frameworkId, rows, dryRun, ctx)
    logger.info(ctx, s"competency.role: import | framework=$frameworkId roles=${rows.size} " +
      s"dryRun=$dryRun changed=${diffs.count(_.changed)}")
    reply("frameworkId" -> frameworkId,
      "dryRun" -> java.lang.Boolean.valueOf(dryRun),
      "roles" -> diffs.map(diffRow).asJava,
      "changed" -> Integer.valueOf(diffs.count(_.changed)))
  }

  // the one competency write that acts on somebody else: the learner is assignUserId, not the token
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

  private def userRoleHistoryRead(request: Request): Unit =
    assignmentHistory(require(request, "historyUserId"), request.getRequestContext)

  private def evidenceImport(request: Request): Unit = {
    val ctx = request.getRequestContext
    val uid = require(request, "importUserId")
    val frameworkId = require(request, "frameworkId")
    val skillId = require(request, "skillId")
    val ok = service.importExternal(uid, frameworkId, skillId, str(request, "sourceId").getOrElse("external"),
      str(request, "issuerId"), longOr(request, "occurredOn", System.currentTimeMillis()), ctx)
    if (!ok) throw new ProjectCommonException(
      ResponseCode.invalidRequestData,
      s"Unresolvable framework, or $skillId is not a leaf skill of it: framework=$frameworkId",
      ResponseCode.CLIENT_ERROR.getResponseCode)
    reply("status" -> "SUCCESS")
  }

  private def evidenceRevoke(request: Request): Unit = {
    service.revokeEvidence(require(request, "revokeUserId"), require(request, "skillId"),
      require(request, "evidenceId"), str(request, "reason").getOrElse("unspecified"), request.getRequestContext)
    reply("status" -> "SUCCESS")
  }

  private def reproject(request: Request): Unit = {
    val ctx = request.getRequestContext
    val uid = require(request, "reprojectUserId")
    val held = service.reproject(uid, ctx)
    logger.info(ctx, s"competency.api: reproject | user=$uid held=$held")
    reply("status" -> "SUCCESS", "held" -> Integer.valueOf(held))
  }

  private def cacheInvalidate(request: Request): Unit = {
    service.invalidate(str(request, "frameworkId").getOrElse(""), request.getRequestContext)
    reply("status" -> "SUCCESS")
  }

  private def roleDef(m: util.Map[String, AnyRef]): RoleDefinition = {
    val code = Option(m.get("roleId")).map(_.toString.trim).filter(_.nonEmpty).getOrElse(
      throw new ProjectCommonException(
        ResponseCode.mandatoryParamsMissing,
        "Every entry in `roles` needs a roleId",
        ResponseCode.CLIENT_ERROR.getResponseCode))
    RoleDefinition(code, Option(m.get("name")).map(_.toString).getOrElse(code), stringsOf(m.get("skills")))
  }

  private def assignmentHistory(uid: String, ctx: RequestContext): Unit = {
    val h = service.roleAssignmentHistory(uid, ctx)
    reply("userId" -> uid, "history" -> h.map(assignmentRow).asJava, "count" -> Integer.valueOf(h.size))
  }

  private def userId(request: Request): String = request.get(JsonKey.USER_ID).asInstanceOf[String]

  private def reply(payload: (String, AnyRef)*): Unit = {
    val response = new Response
    payload.foreach { case (k, v) => response.put(k, v) }
    sender().tell(response, self)
  }

  def configure(ops: CassandraOperation, svc: CompetencyService): CompetencyActor = {
    cassandraOperation = ops; service = svc; this
  }
}
