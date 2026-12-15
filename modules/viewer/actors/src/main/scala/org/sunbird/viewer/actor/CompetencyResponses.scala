package org.sunbird.viewer.actor

import java.util

import org.sunbird.viewer.competency._

import scala.collection.JavaConverters._

// Response maps for CompetencyActor.
object CompetencyResponses {

  def skillEntry(e: SkillEntry, evidence: Option[List[Evidence]]): util.Map[String, AnyRef] = {
    val m = new util.HashMap[String, AnyRef]()
    m.put("skillId", e.skillId)
    m.put("frameworkId", e.frameworkId)
    m.put("sourceType", e.sourceType)
    m.put("attainedOn", new util.Date(e.attainedOn))
    evidence.foreach(ev => m.put("evidence", ev.map(this.evidence).asJava))
    m
  }

  def evidence(ev: Evidence): util.Map[String, AnyRef] = {
    val m = new util.HashMap[String, AnyRef]()
    m.put("evidenceId", ev.evidenceId)
    m.put("sourceType", ev.sourceType)
    m.put("sourceId", ev.sourceId)
    ev.score.foreach(v => m.put("score", java.lang.Double.valueOf(v)))
    ev.maxScore.foreach(v => m.put("maxScore", java.lang.Double.valueOf(v)))
    ev.issuerId.foreach(v => m.put("issuerId", v))
    m.put("occurredOn", new util.Date(ev.occurredOn))
    m.put("revoked", java.lang.Boolean.valueOf(ev.revoked))
    ev.revokedReason.foreach(v => m.put("revokedReason", v))
    m
  }

  // an unresolved role gets no readiness, never a 100 the client would show
  def roleGap(frameworkId: String, roleId: String, measured: Option[(List[GapRow], Int)]): util.Map[String, AnyRef] = {
    val (rows, readiness) = measured.getOrElse((Nil, -1))
    val m = new util.HashMap[String, AnyRef]()
    m.put("role", roleId)
    m.put("frameworkId", frameworkId)
    m.put("resolved", java.lang.Boolean.valueOf(measured.isDefined))
    m.put("readiness", if (measured.isDefined) Integer.valueOf(readiness) else null)
    m.put("required", Integer.valueOf(rows.size))
    m.put("met", Integer.valueOf(rows.count(_.status == GapCalculator.MET)))
    m.put("gap", rows.map(gapRow).asJava)
    m.put("outstanding", GapCalculator.outstanding(rows).asJava)
    m
  }

  def gapRow(r: GapRow): util.Map[String, AnyRef] = {
    val m = new util.HashMap[String, AnyRef]()
    m.put("skillId", r.skillId)
    m.put("status", r.status)
    m
  }

  def candidate(r: RankedCandidate): util.Map[String, AnyRef] = {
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

  def coverageRow(r: CoverageRow): util.Map[String, AnyRef] = {
    val m = new util.HashMap[String, AnyRef]()
    m.put("skillId", r.skillId)
    m.put("status", r.status)
    m.put("taughtBy", r.taughtBy.asJava)
    m
  }

  def diffRow(d: RoleDiff): util.Map[String, AnyRef] = {
    val m = new util.HashMap[String, AnyRef]()
    m.put("roleId", d.roleId)
    m.put("added", d.added.toList.sorted.asJava)
    m.put("removed", d.removed.toList.sorted.asJava)
    m.put("unchanged", d.unchanged.toList.sorted.asJava)
    m.put("rejected", d.rejected.toList.sorted.asJava)
    m.put("changed", java.lang.Boolean.valueOf(d.changed))
    if (d.retired) m.put("retired", java.lang.Boolean.TRUE)
    if (d.reactivated) m.put("reactivated", java.lang.Boolean.TRUE)
    m
  }

  def roleRow(r: RoleDefinition): util.Map[String, AnyRef] = {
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

  def assignmentRow(c: RoleAssignmentChange): util.Map[String, AnyRef] = {
    val m = new util.HashMap[String, AnyRef]()
    m.put("frameworkId", c.frameworkId)
    m.put("assignedRole", c.assignedRole.orNull)
    m.put("targetRoles", c.targetRoles.toList.sorted.asJava)
    m.put("source", c.source)
    m.put("changedBy", c.changedBy.orNull)
    m.put("changedOn", new util.Date(c.changedOn))
    m
  }
}
